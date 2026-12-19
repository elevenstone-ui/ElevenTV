package com.eleventv.tv.data.nfs

import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.data.model.StorageProtocol
import com.eleventv.tv.data.model.TextId
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * NfsClient 端到端测试：本地起一个「够用」的 NFSv3 假服务器（rpcbind + mountd + nfsd 共用
 * 一个端口，按 program 号分发）。
 *
 * 覆盖真正容易写错的协议细节：record marking、AUTH_SYS 凭证、LOOKUP 句柄缓存与 STALE
 * 重解析、READDIRPLUS → READDIR 降级、READ 跨块拼接、WRITE 覆盖截断、MNT 失败与
 * rpcbind 不可达的文案。
 */
class NfsClientTest {

    private lateinit var fake: FakeNfsServer

    @Before
    fun setUp() {
        fake = FakeNfsServer()
        fake.addDir("movies")
        fake.addFile("movies/a.txt", "hello".toByteArray())
        fake.addFile("movies/b.mkv", sample)
        fake.addFile("movies/c.txt", "cee".toByteArray())
    }

    @After
    fun tearDown() {
        fake.close()
    }

    private fun server(
        share: String = "/volume1/media",
        uid: Int = 1000,
        gid: Int = 1000,
    ) = SmbServer(
        id = "nfs-1",
        name = "NAS",
        host = "127.0.0.1",
        port = 2049, // 走 rpcbind 查询到的端口
        share = share,
        protocol = StorageProtocol.NFS,
        nfsUid = uid,
        nfsGid = gid,
    )

    private fun connect(
        share: String = "/volume1/media",
        uid: Int = 1000,
        gid: Int = 1000,
        pipelined: Boolean = false,
    ): NfsClient =
        NfsClient.connect(
            server(share, uid, gid).copy(nfsPipelined = pipelined),
            connectTimeoutMs = 1500,
            ioTimeoutMs = 3000,
            portmapperPort = fake.port,
        )

    private val sample = ByteArray(5000) { (it % 251).toByte() }

    @Test
    fun `列目录带类型与大小`() {
        connect().use { c ->
            val root = c.list("")
            assertEquals(listOf("movies"), root.map { it.name })
            assertTrue(root[0].isDirectory)

            val items = c.list("movies")
            assertEquals(listOf("a.txt", "b.mkv", "c.txt"), items.map { it.name })
            assertFalse(items[0].isDirectory)
            assertEquals(5L, items[0].sizeBytes)
            assertEquals(sample.size.toLong(), items[1].sizeBytes)
        }
    }

    @Test
    fun `READDIRPLUS 不支持时降级到 READDIR 加 LOOKUP`() {
        fake.readdirPlusSupported = false
        connect().use { c ->
            val items = c.list("movies")
            assertEquals(listOf("a.txt", "b.mkv", "c.txt"), items.map { it.name })
            assertEquals(5L, items[0].sizeBytes)
        }
        assertTrue("应当先试过 READDIRPLUS", fake.readdirPlusCalls.get() > 0)
        assertTrue("应当退回 READDIR", fake.readdirCalls.get() > 0)
    }

    @Test
    fun `READDIRPLUS 返回的子句柄直接缓存，读取文件不再额外 LOOKUP`() {
        connect().use { c ->
            val items = c.list("movies")
            assertEquals(3, items.size)
            val afterList = fake.lookupCalls.get()
            assertArrayEquals("hello".toByteArray(), c.readSmall("movies/a.txt", 64))
            assertEquals("a.txt 的句柄应来自 READDIRPLUS", afterList, fake.lookupCalls.get())
            assertArrayEquals("cee".toByteArray(), c.readSmall("movies/c.txt", 64))
            assertEquals("c.txt 的句柄应来自 READDIRPLUS", afterList, fake.lookupCalls.get())
        }
    }

    @Test
    fun `读小文件与分块随机读`() {
        connect().use { c ->
            assertArrayEquals("hello".toByteArray(), c.readSmall("movies/a.txt", 64))

            c.openFile("movies/b.mkv").use { f ->
                assertEquals(sample.size.toLong(), f.size)
                val head = ByteArray(1500)
                assertEquals(1500, f.read(0, head, 0, head.size))
                assertArrayEquals(sample.copyOfRange(0, 1500), head)

                // 跨 readMax(4096) 边界的一次调用，内部应拼两次 READ
                val span = ByteArray(1000)
                assertEquals(1000, f.read(3500, span, 0, span.size))
                assertArrayEquals(sample.copyOfRange(3500, 4500), span)

                val tail = ByteArray(10)
                assertEquals(10, f.read(4500, tail, 0, tail.size))
                assertArrayEquals(sample.copyOfRange(4500, 4510), tail)
                assertEquals(0, f.read(5000, tail, 0, tail.size))
            }
        }
    }

    @Test
    fun `管线模式端到端读写与串行结果一致`() {
        // 开启 L2 管线后走同一套 NfsClient 逻辑：列目录、读小文件、分块随机读、写文件
        // 都必须与串行路径完全一致，证明接线（RpcTransport 二选一）正确。
        connect(pipelined = true).use { c ->
            val names = c.list("movies").map { it.name }
            assertTrue("a.txt 缺失", names.contains("a.txt"))
            assertTrue("b.mkv 缺失", names.contains("b.mkv"))

            assertArrayEquals("hello".toByteArray(), c.readSmall("movies/a.txt", 64))

            c.openFile("movies/b.mkv").use { f ->
                assertEquals(sample.size.toLong(), f.size)
                val span = ByteArray(1000)
                assertEquals(1000, f.read(3500, span, 0, span.size))
                assertArrayEquals(sample.copyOfRange(3500, 4500), span)
                val tail = ByteArray(10)
                assertEquals(10, f.read(4500, tail, 0, tail.size))
                assertArrayEquals(sample.copyOfRange(4500, 4510), tail)
            }

            c.writeFile("movies/new.txt", "pipeline".toByteArray())
            assertArrayEquals("pipeline".toByteArray(), c.readSmall("movies/new.txt", 64))
        }
    }

    // ---------------- 2.3.11（F-26）NFS 单流预取 ----------------

    @Test
    fun `管线模式单流跨块读取预取下一块而串行模式不预取`() {
        fake.concurrentReads = true
        fake.readDelayMs = 40
        // 跨 readMax(4096) 的 5000 字节单次读取：管线模式应预发第 2 块
        connect(pipelined = true).use { c ->
            c.openFile("movies/b.mkv").use { f ->
                val buf = ByteArray(sample.size)
                assertEquals(sample.size, f.read(0, buf, 0, buf.size))
                assertArrayEquals(sample, buf)
            }
        }
        assertTrue(
            "管线模式跨块读取应预取下一块（在途 READ 峰值 ${fake.maxReadsInFlight.get()}）",
            fake.maxReadsInFlight.get() >= 2,
        )

        fake.maxReadsInFlight.set(0)
        connect(pipelined = false).use { c ->
            c.openFile("movies/b.mkv").use { f ->
                val buf = ByteArray(sample.size)
                assertEquals(sample.size, f.read(0, buf, 0, buf.size))
                assertArrayEquals(sample, buf)
            }
        }
        assertEquals("串行模式不应预取（同时最多 1 个 READ 在途）", 1, fake.maxReadsInFlight.get())
    }

    @Test
    fun `管线模式预取遇到 EOF 会作废预取块且连接仍可用`() {
        fake.concurrentReads = true
        fake.readDelayMs = 20
        connect(pipelined = true).use { c ->
            c.openFile("movies/b.mkv").use { f ->
                // 4500 起读 6000：第 1 块请求 4096 但文件只剩 500（eof），
                // 预测发出的第 2 块（offset 8596）应被作废
                val buf = ByteArray(6000)
                val n = f.read(4500, buf, 0, buf.size)
                assertEquals(500, n)
                assertArrayEquals(sample.copyOfRange(4500, 5000), buf.copyOf(n))
            }
            // 作废只注销 xid（迟到应答按未知 xid 丢弃），不应判死连接或串扰后续请求
            assertArrayEquals("hello".toByteArray(), c.readSmall("movies/a.txt", 64))
            c.openFile("movies/b.mkv").use { f ->
                val head = ByteArray(300)
                assertEquals(300, f.read(0, head, 0, head.size))
                assertArrayEquals(sample.copyOfRange(0, 300), head)
            }
        }
    }

    @Test
    fun `管线模式非 EOF 短读时按真实偏移重发且数据完整`() {
        // 服务端每次 READ 只回 1000 字节且不置 EOF：预取按「满读」预测的偏移失效，
        // 应作废预取块并从真实偏移重发，最终数据逐字节一致
        fake.concurrentReads = true
        fake.readCapPerReply = 1000
        connect(pipelined = true).use { c ->
            c.openFile("movies/b.mkv").use { f ->
                val buf = ByteArray(sample.size)
                assertEquals(sample.size, f.read(0, buf, 0, buf.size))
                assertArrayEquals(sample, buf)
            }
            assertArrayEquals("hello".toByteArray(), c.readSmall("movies/a.txt", 64))
        }
    }

    @Test
    fun `读操作文案与错误分类`() {
        connect().use { c ->
            val missing = runCatching { c.readSmall("movies/nope.txt", 64) }.exceptionOrNull()
            assertTrue(missing is NfsException)
            assertTrue((missing as NfsException).notFound)
            assertEquals(TextId.NFS_NOT_FOUND, missing.text?.let { (it as com.eleventv.tv.data.model.AppText.Of).id })

            val tooBig = runCatching { c.readSmall("movies/b.mkv", 10) }.exceptionOrNull() as NfsException
            assertTrue(tooBig.text is com.eleventv.tv.data.model.AppText.Of)
            assertEquals(
                TextId.NFS_TOO_LARGE,
                (tooBig.text as com.eleventv.tv.data.model.AppText.Of).id,
            )

            val isDir = runCatching { c.readSmall("movies", 64) }.exceptionOrNull() as NfsException
            assertEquals(
                TextId.NFS_IS_DIR,
                (isDir.text as com.eleventv.tv.data.model.AppText.Of).id,
            )
        }
    }

    @Test
    fun `写入新文件与覆盖截断`() {
        connect().use { c ->
            c.writeFile("movies/new.nfo", "abc".toByteArray())
            assertArrayEquals("abc".toByteArray(), fake.dataOf("movies/new.nfo"))

            // 原文件 hello 比新内容长：必须先 SETATTR size=0，否则尾部残留 "lo"
            c.writeFile("movies/a.txt", "xy".toByteArray())
            assertArrayEquals("xy".toByteArray(), fake.dataOf("movies/a.txt"))
            assertArrayEquals("xy".toByteArray(), c.readSmall("movies/a.txt", 64))
        }
    }

    @Test
    fun `拒绝非法相对路径`() {
        connect().use { c ->
            val up = runCatching { c.readSmall("movies/../secret", 64) }.exceptionOrNull()
            assertTrue(up is NfsException)
            assertEquals(
                TextId.NFS_BAD_PATH,
                ((up as NfsException).text as com.eleventv.tv.data.model.AppText.Of).id,
            )
            val writeUp = runCatching { c.writeFile("movies/../../escape", ByteArray(1)) }.exceptionOrNull()
            assertTrue(writeUp is NfsException)
        }
    }

    @Test
    fun `句柄 STALE 时清缓存并从根重新解析`() {
        connect().use { c ->
            assertArrayEquals("hello".toByteArray(), c.readSmall("movies/a.txt", 64))
            // 让已缓存的 movies 句柄失效：下一次 LOOKUP 会拿到 STALE
            fake.staleFhs += fake.fhOf("movies")
            // c.txt 未缓存，解析时会用缓存的 movies 句柄做 LOOKUP → STALE → 重解析
            assertArrayEquals("cee".toByteArray(), c.readSmall("movies/c.txt", 64))
        }
    }

    @Test
    fun `AUTH_SYS 使用配置的 uid 与 gid`() {
        connect(uid = 1200, gid = 1300).use { c ->
            c.list("movies")
        }
        assertEquals(1200, fake.lastUid.get())
        assertEquals(1300, fake.lastGid.get())
    }

    @Test
    fun `挂载失败给出文案`() {
        fake.mntStatus = 2
        val e = runCatching { connect() }.exceptionOrNull()
        assertTrue(e is NfsException)
        assertEquals(
            TextId.NFS_MOUNT_FAILED,
            ((e as NfsException).text as com.eleventv.tv.data.model.AppText.Of).id,
        )
    }

    @Test
    fun `导出路径为空时不发请求直接报错`() {
        val e = runCatching { connect(share = "  ") }.exceptionOrNull()
        assertTrue(e is NfsException)
        assertEquals(
            TextId.NFS_EXPORT_REQUIRED,
            ((e as NfsException).text as com.eleventv.tv.data.model.AppText.Of).id,
        )
    }

    @Test
    fun `rpcbind 不可达时报 RPCBIND 失败`() {
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val e = runCatching {
            NfsClient.connect(
                server(),
                connectTimeoutMs = 500,
                ioTimeoutMs = 500,
                portmapperPort = closedPort,
            )
        }.exceptionOrNull()
        assertTrue("实际: $e", e is NfsException)
        assertEquals(
            TextId.NFS_RPCBIND_FAILED,
            ((e as NfsException).text as com.eleventv.tv.data.model.AppText.Of).id,
        )
    }

    @Test
    fun `关闭连接不再发 UMNT 且立即返回`() {
        val c = connect()
        c.list("movies")
        val begin = System.nanoTime()
        c.close()
        val elapsedMs = (System.nanoTime() - begin) / 1_000_000
        assertTrue("close() 不应等待 UMNT 应答，实际 ${elapsedMs}ms", elapsedMs < 300)
        assertEquals(
            "2.3.5 起 close() 不再发 UMNT（半死连接下等应答会阻塞 30s）",
            0,
            fake.umntCalls.get(),
        )
    }

    @Test
    fun `AUTH_SYS 凭证体按 XDR 编码`() {
        val body = buildAuthSys(1200, 1300)
        val r = XdrReader(body)
        assertEquals(0, r.u32()) // stamp
        assertEquals("eleventv", r.string()) // machinename
        assertEquals(1200, r.u32())
        assertEquals(1300, r.u32())
        assertEquals(0, r.u32()) // 无附加组
    }

    @Test
    fun `XdrReader opaqueInto 直接写入目标缓冲并校验边界`() {
        val w = XdrWriter()
        w.u32(7)
        w.opaque(byteArrayOf(1, 2, 3, 4, 5))
        val bytes = w.raw()

        val r = XdrReader(bytes)
        assertEquals(7, r.u32())
        val dst = ByteArray(8) { 9 }
        val len = r.opaqueInto(dst, 1, copyBytes = 3, maxBytes = 16)
        assertEquals(5, len)
        assertEquals(0, r.remaining)
        assertArrayEquals(byteArrayOf(9, 1, 2, 3, 9, 9, 9, 9), dst)

        // copyBytes 超过字段长度、目标数组装不下，都必须拒绝而不是越界写
        val overCopy = runCatching {
            XdrReader(bytes).apply { u32() }.opaqueInto(dst, 0, copyBytes = 6, maxBytes = 16)
        }.exceptionOrNull()
        assertTrue(overCopy is NfsException)
        val overflow = runCatching {
            XdrReader(bytes).apply { u32() }.opaqueInto(ByteArray(2), 0, copyBytes = 3, maxBytes = 16)
        }.exceptionOrNull()
        assertTrue(overflow is NfsException)
        val tooLong = runCatching {
            XdrReader(bytes).apply { u32() }.opaqueInto(dst, 0, copyBytes = 1, maxBytes = 4)
        }.exceptionOrNull()
        assertTrue(tooLong is NfsException)
    }

    @Test
    fun `RPC 记录读取兼容单分片与多分片并限制总长度`() {
        fun frame(payload: ByteArray, last: Boolean): ByteArray {
            val h = (if (last) 0x8000_0000.toInt() else 0) or payload.size
            return byteArrayOf(
                (h ushr 24).toByte(),
                (h ushr 16).toByte(),
                (h ushr 8).toByte(),
                h.toByte(),
            ) + payload
        }
        fun read(bytes: ByteArray, max: Int = 1024): ByteArray =
            RpcConnection.readRecord(BufferedInputStream(ByteArrayInputStream(bytes)), max)

        assertArrayEquals("hello".toByteArray(), read(frame("hello".toByteArray(), last = true)))
        val two = frame("abc".toByteArray(), last = false) + frame("defg".toByteArray(), last = true)
        assertArrayEquals("abcdefg".toByteArray(), read(two))

        val tooBig = runCatching { read(frame(ByteArray(10), last = true), max = 4) }.exceptionOrNull()
        assertTrue(tooBig is NfsException)
        assertEquals(
            TextId.NFS_BAD_REPLY,
            ((tooBig as NfsException).text as com.eleventv.tv.data.model.AppText.Of).id,
        )
        // 多分片累加超限同样拦截，避免恶意分片绕过单条长度检查
        val multiTooBig = runCatching {
            read(frame(ByteArray(4), last = false) + frame(ByteArray(4), last = true), max = 6)
        }.exceptionOrNull()
        assertTrue(multiTooBig is NfsException)
    }
}

/**
 * 本地假 NFSv3 服务端。只实现 NfsClient 用到的过程，数据放在内存里。
 */
private class FakeNfsServer : Closeable {

    private data class Node(
        val path: String,
        val name: String,
        val dir: Boolean,
        var data: ByteArray = ByteArray(0),
    )

    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port: Int = server.localPort
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "fake-nfs").apply { isDaemon = true }
    }

    private val nodes = LinkedHashMap<String, Node>()
    val staleFhs: MutableSet<String> = HashSet()
    var readdirPlusSupported: Boolean = true
    var mntStatus: Int = 0
    /** 2.3.11（F-26）：并发处理同一连接上的 READ（模拟真实 nfsd 多线程），用于验证预取重叠 */
    var concurrentReads: Boolean = false
    /** 每次 READ 处理前的人为延迟，让并发在途可观测 */
    var readDelayMs: Long = 0
    /** 单次 READ 应答最多返回的字节数（模拟非 EOF 短读；默认不限制） */
    var readCapPerReply: Int = Int.MAX_VALUE
    val readsInFlight = AtomicInteger(0)
    val maxReadsInFlight = AtomicInteger(0)
    val readdirPlusCalls = AtomicInteger(0)
    val readdirCalls = AtomicInteger(0)
    val lookupCalls = AtomicInteger(0)
    val umntCalls = AtomicInteger(0)
    val lastUid = AtomicInteger(-1)
    val lastGid = AtomicInteger(-1)

    init {
        nodes[""] = Node("", "", true)
        pool.execute { acceptLoop() }
    }

    fun addDir(path: String) {
        val parent = path.substringBeforeLast('/', "")
        val name = path.substringAfterLast('/')
        nodes[path] = Node(path, name, true)
        // 父目录必须存在（测试里按层级调用 addDir）
        assertTrue(parent.isEmpty() || nodes.containsKey(parent))
    }

    fun addFile(path: String, bytes: ByteArray) {
        val parent = path.substringBeforeLast('/', "")
        val name = path.substringAfterLast('/')
        assertTrue(nodes[parent]?.dir == true)
        nodes[path] = Node(path, name, false, bytes.copyOf())
    }

    fun dataOf(path: String): ByteArray = nodes[path]?.data ?: error("no file $path")

    fun fhOf(path: String): String = "FH:$path"

    private fun fhBytes(path: String) = "FH:$path".toByteArray(Charsets.UTF_8)

    private fun bytesToPath(bytes: ByteArray): String = String(bytes, Charsets.UTF_8).removePrefix("FH:")

    private fun childrenOf(dirPath: String): List<Node> = nodes.values.filter { n ->
        n.path != dirPath && n.path.substringBeforeLast('/', "") == dirPath
    }

    private fun acceptLoop() {
        while (!server.isClosed) {
            val sock = try {
                server.accept()
            } catch (_: IOException) {
                break
            }
            pool.execute { handleConn(sock) }
        }
    }

    private fun handleConn(sock: Socket) {
        sock.use { s ->
            val input = BufferedInputStream(s.getInputStream())
            val output = BufferedOutputStream(s.getOutputStream())
            try {
                while (true) {
                    val rec = readRecord(input) ?: break
                    if (concurrentReads && isReadCall(rec)) {
                        pool.execute {
                            val resp = handleCall(rec)
                            runCatching { synchronized(output) { writeRecord(output, resp) } }
                        }
                    } else {
                        val resp = handleCall(rec)
                        synchronized(output) { writeRecord(output, resp) }
                    }
                }
            } catch (_: IOException) {
                // 客户端关连接
            }
        }
    }

    private fun writeRecord(output: BufferedOutputStream, resp: ByteArray) {
        val out = ByteArrayOutputStream(resp.size + 4)
        val header = 0x8000_0000.toInt() or resp.size
        out.write((header ushr 24) and 0xFF)
        out.write((header ushr 16) and 0xFF)
        out.write((header ushr 8) and 0xFF)
        out.write(header and 0xFF)
        out.write(resp)
        output.write(out.toByteArray())
        output.flush()
    }

    /** CALL record 的第 6 个 u32 是 procedure 号（xid/msgtype/rpcvers/prog/vers/proc） */
    private fun isReadCall(rec: ByteArray): Boolean = runCatching {
        val r = XdrReader(rec)
        repeat(5) { r.u32() }
        r.u32() == NfsConst.PROC_READ
    }.getOrDefault(false)

    private fun readRecord(input: BufferedInputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        while (true) {
            val h = readU32(input) ?: return null
            val last = (h and 0x8000_0000.toInt()) != 0
            val len = h and 0x7FFF_FFFF
            val buf = ByteArray(len)
            var got = 0
            while (got < len) {
                val n = input.read(buf, got, len - got)
                if (n < 0) return null
                got += n
            }
            out.write(buf)
            if (last) return out.toByteArray()
        }
    }

    private fun readU32(input: BufferedInputStream): Int? {
        val b0 = input.read()
        val b1 = input.read()
        val b2 = input.read()
        val b3 = input.read()
        if (b0 < 0 || b1 < 0 || b2 < 0 || b3 < 0) return null
        return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
    }

    private fun handleCall(rec: ByteArray): ByteArray {
        val r = XdrReader(rec)
        val xid = r.u32()
        check(r.u32() == 0) { "not a CALL" }
        check(r.u32() == 2) { "bad rpc version" }
        val prog = r.u32()
        val vers = r.u32()
        val proc = r.u32()
        val credFlavor = r.u32()
        val cred = r.opaque(1024)
        r.u32() // verf flavor
        r.opaque(1024) // verf body
        if (credFlavor == 1 && cred.isNotEmpty()) {
            val cr = XdrReader(cred)
            cr.u32()
            cr.string()
            lastUid.set(cr.u32())
            lastGid.set(cr.u32())
        }
        val args = r.restReader()
        val body = dispatch(prog, vers, proc, args)
        val w = XdrWriter(32 + body.size)
        w.u32(xid)
        w.u32(1) // REPLY
        w.u32(0) // MSG_ACCEPTED
        w.u32(0) // verf flavor AUTH_NONE
        w.u32(0) // verf len
        w.u32(0) // SUCCESS
        return w.raw() + body
    }

    private fun dispatch(prog: Int, vers: Int, proc: Int, args: XdrReader): ByteArray = when (prog) {
        100000 -> {
            // GETPORT: 不论查询哪个程序都返回本服务端口
            args.u32(); args.u32(); args.u32(); args.u32()
            XdrWriter().apply { u32(port) }.raw()
        }
        100005 -> when (proc) {
            1 -> mnt(args)
            3 -> {
                umntCalls.incrementAndGet()
                XdrWriter().apply { u32(0) }.raw() // UMNT
            }
            else -> XdrWriter().apply { u32(0) }.raw()
        }
        100003 -> nfs(proc, args)
        else -> XdrWriter().apply { u32(0) }.raw()
    }

    private fun mnt(args: XdrReader): ByteArray {
        val exportPath = args.string()
        return XdrWriter(128).apply {
            if (mntStatus != 0 || exportPath != "/volume1/media") {
                u32(if (mntStatus != 0) mntStatus else 2)
            } else {
                u32(0)
                opaque(fhBytes(""))
                u32(1) // auth flavors 数量
                u32(1) // AUTH_SYS
            }
        }.raw()
    }

    private fun nfs(proc: Int, a: XdrReader): ByteArray = when (proc) {
        NfsConst.PROC_FSINFO -> {
            a.opaque(128)
            XdrWriter(128).apply {
                u32(0)
                bool(false) // obj_attributes
                u32(64 * 1024) // rtmax
                u32(4096) // rtpref
                u32(4096) // rtmult
                u32(64 * 1024) // wtmax
                u32(4096) // wtpref
                u32(4096) // wtmult
                u32(4096) // dtpref
                u64(1L shl 40) // maxfilesize
                u32(0); u32(1) // time_delta
                u32(0) // properties
            }.raw()
        }
        NfsConst.PROC_GETATTR -> {
            val fh = bytesToPath(a.opaque(128))
            val n = resolveFh(fh)
            XdrWriter(128).apply {
                if (n == null) {
                    u32(NfsConst.ERR_STALE)
                } else {
                    u32(0)
                    writeAttr(n)
                }
            }.raw()
        }
        NfsConst.PROC_LOOKUP -> {
            lookupCalls.incrementAndGet()
            val dirFh = bytesToPath(a.opaque(128))
            val name = a.string()
            val dir = resolveFh(dirFh)
            XdrWriter(160).apply {
                when {
                    dir == null -> u32(NfsConst.ERR_STALE)
                    !dir.dir -> u32(NfsConst.ERR_NOTDIR)
                    else -> {
                        val child = childOf(dir, name)
                        if (child == null) {
                            u32(NfsConst.ERR_NOENT)
                        } else {
                            u32(0)
                            opaque(fhBytes(child.path))
                            postAttr(child)
                            postAttr(dir)
                        }
                    }
                }
            }.raw()
        }
        NfsConst.PROC_READDIRPLUS -> {
            val fh = bytesToPath(a.opaque(128))
            readdirPlusCalls.incrementAndGet()
            val dir = resolveFh(fh)
            XdrWriter(512).apply {
                when {
                    !readdirPlusSupported -> u32(NfsConst.ERR_NOTSUPP)
                    dir == null -> u32(NfsConst.ERR_STALE)
                    !dir.dir -> u32(NfsConst.ERR_NOTDIR)
                    else -> {
                        u32(0)
                        postAttr(dir)
                        fixed(ByteArray(8))
                        var cookie = 1L
                        for (child in childrenOf(dir.path)) {
                            bool(true)
                            u64(cookie)
                            string(child.name)
                            u64(cookie)
                            postAttr(child)
                            bool(true)
                            opaque(fhBytes(child.path))
                            cookie++
                        }
                        bool(false)
                        bool(true) // eof
                    }
                }
            }.raw()
        }
        NfsConst.PROC_READDIR -> {
            val fh = bytesToPath(a.opaque(128))
            readdirCalls.incrementAndGet()
            val dir = resolveFh(fh)
            XdrWriter(512).apply {
                when {
                    dir == null -> u32(NfsConst.ERR_STALE)
                    !dir.dir -> u32(NfsConst.ERR_NOTDIR)
                    else -> {
                        u32(0)
                        postAttr(dir)
                        fixed(ByteArray(8))
                        var cookie = 1L
                        for (child in childrenOf(dir.path)) {
                            bool(true)
                            u64(cookie)
                            string(child.name)
                            u64(cookie)
                            cookie++
                        }
                        bool(false)
                        bool(true)
                    }
                }
            }.raw()
        }
        NfsConst.PROC_READ -> {
            val fh = bytesToPath(a.opaque(128))
            val offset = a.u64()
            val requested = a.u32()
            val node = resolveFh(fh)
            val inflight = readsInFlight.incrementAndGet()
            maxReadsInFlight.accumulateAndGet(inflight) { x, y -> maxOf(x, y) }
            try {
                if (readDelayMs > 0) Thread.sleep(readDelayMs)
                val count = if (readCapPerReply in 1 until requested) readCapPerReply else requested
                XdrWriter(1024).apply {
                    when {
                        node == null -> u32(NfsConst.ERR_STALE)
                        node.dir -> u32(NfsConst.ERR_ISDIR)
                        else -> {
                            val start = offset.coerceAtMost(node.data.size.toLong()).toInt()
                            val end = (start + count).coerceAtMost(node.data.size)
                            val slice = if (start <= end) node.data.copyOfRange(start, end) else ByteArray(0)
                            u32(0)
                            postAttr(node)
                            u32(slice.size)
                            bool(start + slice.size >= node.data.size)
                            opaque(slice)
                        }
                    }
                }.raw()
            } finally {
                readsInFlight.decrementAndGet()
            }
        }
        NfsConst.PROC_WRITE -> {
            val fh = bytesToPath(a.opaque(128))
            val offset = a.u64()
            val count = a.u32()
            a.u32() // stable
            val data = a.opaque(1 shl 20)
            val node = resolveFh(fh)
            XdrWriter(128).apply {
                when {
                    node == null -> u32(NfsConst.ERR_STALE)
                    node.dir -> u32(NfsConst.ERR_ISDIR)
                    else -> {
                        val need = (offset + data.size).toInt()
                        val next = if (need > node.data.size) node.data.copyOf(need) else node.data
                        System.arraycopy(data, 0, next, offset.toInt(), data.size)
                        node.data = next
                        u32(0)
                        skipWcc()
                        u32(count)
                        u32(2) // FILE_SYNC
                        u64(0x1122_3344_5566_7788L) // writeverf3
                    }
                }
            }.raw()
        }
        NfsConst.PROC_CREATE -> {
            val dirFh = bytesToPath(a.opaque(128))
            val name = a.string()
            val dir = resolveFh(dirFh)
            XdrWriter(160).apply {
                when {
                    dir == null -> u32(NfsConst.ERR_STALE)
                    !dir.dir -> u32(NfsConst.ERR_NOTDIR)
                    childOf(dir, name) != null -> u32(NfsConst.ERR_EXIST)
                    else -> {
                        val path = if (dir.path.isEmpty()) name else "${dir.path}/$name"
                        val n = Node(path, name, false)
                        nodes[path] = n
                        u32(0)
                        bool(true)
                        opaque(fhBytes(path))
                        postAttr(n)
                        skipWcc()
                    }
                }
            }.raw()
        }
        NfsConst.PROC_SETATTR -> {
            val fh = bytesToPath(a.opaque(128))
            val hasMode = a.bool()
            if (hasMode) a.u32()
            val hasUid = a.bool()
            if (hasUid) a.u32()
            val hasGid = a.bool()
            if (hasGid) a.u32()
            val hasSize = a.bool()
            val newSize = if (hasSize) a.u64() else null
            val atime = a.u32()
            if (atime == 2) { a.u32(); a.u32() }
            val mtime = a.u32()
            if (mtime == 2) { a.u32(); a.u32() }
            a.bool() // guard
            val node = resolveFh(fh)
            XdrWriter(64).apply {
                when {
                    node == null -> u32(NfsConst.ERR_STALE)
                    newSize != null -> {
                        val size = newSize.toInt()
                        node.data = if (size <= node.data.size) {
                            node.data.copyOf(size)
                        } else {
                            node.data.copyOf(size)
                        }
                        u32(0)
                        skipWcc()
                    }
                    else -> {
                        u32(0)
                        skipWcc()
                    }
                }
            }.raw()
        }
        NfsConst.PROC_COMMIT -> {
            a.opaque(128); a.u64(); a.u32()
            XdrWriter(64).apply {
                u32(0)
                skipWcc()
                u64(0x1122_3344_5566_7788L)
            }.raw()
        }
        else -> XdrWriter().apply { u32(NfsConst.ERR_NOTSUPP) }.raw()
    }

    private fun resolveFh(path: String): Node? {
        // 一次性失效：命中后移除，让客户端清缓存重解析时能拿到同一个节点的新句柄
        if (staleFhs.remove("FH:$path")) return null
        return nodes[path]
    }

    private fun childOf(dir: Node, name: String): Node? {
        val path = if (dir.path.isEmpty()) name else "${dir.path}/$name"
        return nodes[path]
    }

    private fun XdrWriter.postAttr(node: Node?) {
        if (node == null) {
            bool(false)
        } else {
            bool(true)
            writeAttr(node)
        }
    }

    private fun XdrWriter.writeAttr(node: Node) {
        val dir = node.dir
        val type = if (dir) FAttr.TYPE_DIR else FAttr.TYPE_REG
        u32(type)
        u32(if (dir) 0b111_101_101 else 0b110_100_100) // mode
        u32(if (dir) 2 else 1) // nlink
        u32(1000) // uid
        u32(1000) // gid
        u64(node.data.size.toLong()) // size
        u64(4096) // used
        u32(0); u32(0) // rdev
        u64(1) // fsid
        u64(node.path.hashCode().toLong() and 0xFFFF_FFFFL) // fileid
        u32(1_700_000_000); u32(0) // atime
        u32(1_700_000_100); u32(0) // mtime
        u32(1_700_000_200); u32(0) // ctime
    }

    private fun XdrWriter.skipWcc() {
        bool(false) // pre_op_attr
        bool(false) // post_op_attr
    }

    override fun close() {
        runCatching { server.close() }
        pool.shutdownNow()
    }
}
