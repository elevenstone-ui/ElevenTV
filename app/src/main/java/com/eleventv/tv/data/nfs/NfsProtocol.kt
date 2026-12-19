package com.eleventv.tv.data.nfs

import com.eleventv.tv.data.model.AppText
import com.eleventv.tv.data.model.TextId
import com.eleventv.tv.data.model.text
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * NFS 客户端异常。
 *
 * [message] 只写给日志/诊断；界面展示统一走 [text]（见 `Throwable.userText()`）。
 */
class NfsException(
    message: String,
    cause: Throwable? = null,
    /** 服务器明确回了 NOENT：重试没有意义 */
    val notFound: Boolean = false,
    /** 文件句柄失效（STALE），清缓存/重挂载后可恢复 */
    val stale: Boolean = false,
    val text: AppText? = null,
    /** NFS3ERR_*；0 表示非协议层错误。READDIRPLUS 回 NOTSUPP 时要据此降级 */
    internal val nfsStatus: Int = 0,
) : IOException(message, cause)

internal object NfsConst {
    const val RPC_VERSION = 2
    const val MSG_CALL = 0
    const val MSG_REPLY = 1
    const val AUTH_NONE = 0
    const val AUTH_SYS = 1
    const val PROG_PORTMAP = 100000
    const val VERS_PORTMAP = 2
    const val PROC_GETPORT = 3
    const val PROG_MOUNT = 100005
    const val VERS_MOUNT = 3
    const val MOUNT_MNT = 1
    const val MOUNT_UMNT = 3
    const val PROG_NFS = 100003
    const val VERS_NFS = 3
    const val PROC_GETATTR = 1
    const val PROC_SETATTR = 2
    const val PROC_LOOKUP = 3
    const val PROC_READ = 6
    const val PROC_WRITE = 7
    const val PROC_CREATE = 8
    const val PROC_READDIR = 16
    const val PROC_READDIRPLUS = 17
    const val PROC_FSINFO = 19
    const val PROC_COMMIT = 21
    const val IPPROTO_TCP = 6

    // NFSv3 状态码（RFC 1813）。注意 STALE=70，不是 NFSv4 的 10008/116。
    const val OK = 0
    const val ERR_PERM = 1
    const val ERR_NOENT = 2
    const val ERR_IO = 5
    const val ERR_ACCES = 13
    const val ERR_EXIST = 17
    const val ERR_NOTDIR = 20
    const val ERR_ISDIR = 21
    const val ERR_INVAL = 22
    const val ERR_NOSPC = 28
    const val ERR_ROFS = 30
    const val ERR_NAMETOOLONG = 63
    const val ERR_NOTEMPTY = 66
    const val ERR_STALE = 70
    const val ERR_BADHANDLE = 10001
    const val ERR_NOTSUPP = 10004
    const val ERR_SERVERFAULT = 10006
}

/** XDR 写入器。所有多字节字段大端；变长 opaque 尾部补零到 4 字节。 */
internal class XdrWriter(initial: Int = 256) {
    private val out = ByteArrayOutputStream(initial)

    fun u32(v: Int) {
        out.write((v ushr 24) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    fun u64(v: Long) {
        u32((v ushr 32).toInt())
        u32(v.toInt())
    }

    fun bool(b: Boolean) = u32(if (b) 1 else 0)

    /** 定长 opaque（如 cookieverf3 8 字节）：不带长度前缀，仍补零到 4 字节 */
    fun fixed(bytes: ByteArray) {
        out.write(bytes)
        pad(bytes.size)
    }

    fun opaque(bytes: ByteArray) {
        u32(bytes.size)
        fixed(bytes)
    }

    fun string(s: String) = opaque(s.toByteArray(StandardCharsets.UTF_8))

    fun raw(): ByteArray = out.toByteArray()

    private fun pad(size: Int) {
        val rem = size % 4
        if (rem != 0) repeat(4 - rem) { out.write(0) }
    }
}

/** XDR 读取器：任何越界/负长度都立即抛错，不能让损坏响应触发 OOM 或死循环。 */
internal class XdrReader(private val data: ByteArray, start: Int = 0) {
    private var pos = start

    val remaining: Int get() = data.size - pos

    private fun need(n: Int) {
        // 用减法判越界：pos + n 在极端大 n 下会整数溢出成负数，绕过检查
        if (n < 0 || pos < 0 || pos > data.size || n > data.size - pos) {
            throw NfsException(
                "truncated XDR reply (need $n at $pos/${data.size})",
                text = text(TextId.NFS_BAD_REPLY, "truncated at $pos/${data.size}"),
            )
        }
    }

    fun u32(): Int {
        need(4)
        val b0 = data[pos].toInt() and 0xFF
        val b1 = data[pos + 1].toInt() and 0xFF
        val b2 = data[pos + 2].toInt() and 0xFF
        val b3 = data[pos + 3].toInt() and 0xFF
        pos += 4
        return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
    }

    fun u32U(): Long = u32().toLong() and 0xFFFF_FFFFL

    fun u64(): Long {
        val hi = u32U()
        val lo = u32U()
        return (hi shl 32) or lo
    }

    fun bool(): Boolean = u32() != 0

    fun fixed(size: Int): ByteArray {
        need(size)
        val out = data.copyOfRange(pos, pos + size)
        pos += size
        val rem = size % 4
        if (rem != 0) skip(4 - rem)
        return out
    }

    fun opaque(maxBytes: Int): ByteArray {
        val n = u32()
        if (n < 0 || n > maxBytes) {
            throw NfsException(
                "XDR opaque length out of range: $n (max $maxBytes)",
                text = text(TextId.NFS_BAD_REPLY, "length $n > $maxBytes"),
            )
        }
        return fixed(n)
    }

    /**
     * 读一个变长 opaque 字段，把前 [copyBytes] 字节**直接**拷进 [dst] 的 [dstOffset]，
     * 剩余字节和 4 字节对齐填充只跳过、不分配。
     *
     * 大文件 READ 的关键路径：返回的 `data` 通常 64KB～1MB，以前 `opaque()` 先整块
     * `copyOfRange` 再被调用方 `arraycopy` 到目标缓冲，白多一份峰值内存。这里连
     * 返回数组都不建，直接落到播放器的目标数组里。返回字段的真实长度，供调用方核对
     * `count` 是否越界。
     */
    fun opaqueInto(dst: ByteArray, dstOffset: Int, copyBytes: Int, maxBytes: Int): Int {
        val n = u32()
        if (n < 0 || n > maxBytes) {
            throw NfsException(
                "XDR opaque length out of range: $n (max $maxBytes)",
                text = text(TextId.NFS_BAD_REPLY, "length $n > $maxBytes"),
            )
        }
        if (copyBytes < 0 || copyBytes > n || dstOffset < 0 || dstOffset > dst.size ||
            copyBytes > dst.size - dstOffset
        ) {
            throw NfsException(
                "XDR opaqueInto out of range: copy=$copyBytes len=$n dst=$dstOffset/${dst.size}",
                text = text(TextId.NFS_BAD_REPLY, "opaque buffer overflow"),
            )
        }
        val pad = (4 - (n and 3)) and 3
        val padded = n.toLong() + pad
        if (padded > Int.MAX_VALUE) {
            throw NfsException(
                "XDR opaque length overflow: $n",
                text = text(TextId.NFS_BAD_REPLY, "opaque length overflow"),
            )
        }
        need(padded.toInt())
        if (copyBytes > 0) System.arraycopy(data, pos, dst, dstOffset, copyBytes)
        pos += n + pad
        return n
    }

    fun string(maxBytes: Int = 4096): String {
        val bytes = opaque(maxBytes)
        // 字符串里不该出现 NUL；留着会污染日志与文件系统调用
        return String(bytes, StandardCharsets.UTF_8).trimEnd('\u0000')
    }

    fun skip(n: Int) {
        need(n)
        pos += n
    }

    fun restReader(): XdrReader = XdrReader(data, pos)
}

/**
 * RPC 传输接口：串行 [RpcConnection] 与管线 [PipelinedRpcConnection] 共用。
 *
 * 抽接口是为了让 [NfsClient] 按服务器开关二选一，而两条路径各自独立、互不污染：
 * 串行路径保留 2.2.29 的原子关闭语义，管线路径单独可测。
 */
/**
 * 一次已提交但尚未取回复的异步 RPC 调用句柄（2.3.11 / F-26 单流预取）。
 *
 * - [await]：等待应答并解析；只能消费一次，失败抛 [NfsException] / [CancellationException]；
 * - [cancel]：放弃等待，注销 xid 并归还在途名额，不判死连接、不阻塞等服务端应答；
 *   迟到的应答到达后因查不到 xid 被 reader 丢弃（与超时作废同一机制）。
 */
internal interface RpcCallHandle {
    fun await(): XdrReader
    fun cancel()
}

internal interface RpcTransport : Closeable {
    fun call(
        prog: Int,
        vers: Int,
        proc: Int,
        authBody: ByteArray?,
        args: ByteArray,
        maxReplyBytes: Int = RpcConnection.MAX_REPLY_BYTES,
        opLabel: String = "rpc($prog/$proc)",
    ): XdrReader

    /**
     * 异步提交一次调用（仅管线连接支持）。默认返回 null 表示不支持，调用方退回同步 [call]。
     *
     * @param waitSlot=false 时只在有空闲在途名额时提交，拿不到返回 null（预取不能挤占
     *   并发扫描/播放的在途名额，也不排队等待）；true 时与 [call] 相同地排队等待名额。
     */
    fun submit(
        prog: Int,
        vers: Int,
        proc: Int,
        authBody: ByteArray?,
        args: ByteArray,
        maxReplyBytes: Int = RpcConnection.MAX_REPLY_BYTES,
        opLabel: String = "rpc($prog/$proc)",
        waitSlot: Boolean = true,
    ): RpcCallHandle? = null

    fun isOpen(): Boolean
}

/** 一次已建立的 TCP RPC 连接（ONC record marking）。同一连接上的调用用对象锁串行。 */
internal class RpcConnection(
    private val socket: Socket,
    private val readTimeoutMs: Int,
) : RpcTransport {

    private val input = BufferedInputStream(socket.getInputStream())
    private val output = BufferedOutputStream(socket.getOutputStream())
    private val xid = AtomicInteger((System.nanoTime() and 0x3FFF_FFFF).toInt().coerceAtLeast(1))
    // 关闭态用原子量：close() 可能在任意线程（播放器释放、扫描取消）调用，
    // 不能再和 call() 抢同一把对象锁，否则阻塞在 socket 读上的调用会把 close() 卡到超时
    private val broken = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    override fun call(
        prog: Int,
        vers: Int,
        proc: Int,
        authBody: ByteArray?,
        args: ByteArray,
        maxReplyBytes: Int,
        opLabel: String,
    ): XdrReader {
        synchronized(this) {
            if (closed.get() || broken.get()) {
                throw NfsException(
                    "NFS connection closed",
                    text = text(TextId.NFS_CLOSED),
                )
            }
            val id = xid.updateAndGet { if (it == 0x7FFF_FFFF || it == 0) 1 else it + 1 }
            val message = buildCallMessage(id, prog, vers, proc, authBody, args)
            try {
                socket.soTimeout = readTimeoutMs
                val header = (0x8000_0000.toInt()) or message.size
                output.write((header ushr 24) and 0xFF)
                output.write((header ushr 16) and 0xFF)
                output.write((header ushr 8) and 0xFF)
                output.write(header and 0xFF)
                output.write(message)
                output.flush()
                val reply = readRecord(input, maxReplyBytes)
                return parseReply(reply, id, prog, vers, proc, opLabel)
            } catch (e: NfsException) {
                throw e
            } catch (e: SocketTimeoutException) {
                closeQuietly()
                throw NfsException(
                    "$opLabel timeout after ${readTimeoutMs}ms",
                    e,
                    text = text(TextId.NFS_TIMEOUT, readTimeoutMs, opLabel),
                )
            } catch (e: IOException) {
                closeQuietly()
                // 被 close() 主动打断的阻塞读：报「连接已关闭」，不报成网络 IO 错误
                if (closed.get()) {
                    throw NfsException("NFS connection closed", e, text = text(TextId.NFS_CLOSED))
                }
                throw NfsException(
                    "$opLabel io error: ${e.message ?: e.javaClass.simpleName}",
                    e,
                    text = text(TextId.NFS_IO_FAILED, opLabel, e.message ?: e.javaClass.simpleName),
                )
            }
        }
    }

    override fun isOpen(): Boolean =
        !closed.get() && !broken.get() && socket.isConnected && !socket.isClosed

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        broken.set(true)
        // 不抢 call() 的对象锁：先关 socket 立即唤醒阻塞中的 read，再释放流
        runCatching { socket.close() }
        runCatching { input.close() }
        runCatching { output.close() }
    }

    private fun closeQuietly() {
        broken.set(true)
        runCatching { socket.close() }
        runCatching { input.close() }
        runCatching { output.close() }
    }

    companion object {
        const val MAX_REPLY_BYTES = 8 * 1024 * 1024

        fun open(
            host: String,
            port: Int,
            connectTimeoutMs: Int,
            readTimeoutMs: Int,
            label: String,
        ): RpcConnection {
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.soTimeout = readTimeoutMs
                socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
                return RpcConnection(socket, readTimeoutMs)
            } catch (e: Exception) {
                runCatching { socket.close() }
                throw NfsException(
                    "connect $label $host:$port failed: ${e.message ?: e.javaClass.simpleName}",
                    e,
                    text = text(TextId.NFS_CONNECT_FAILED, host, port),
                )
            }
        }

        fun buildCallMessage(
            id: Int,
            prog: Int,
            vers: Int,
            proc: Int,
            authBody: ByteArray?,
            args: ByteArray,
        ): ByteArray {
            val w = XdrWriter(64 + args.size)
            w.u32(id)
            w.u32(NfsConst.MSG_CALL)
            w.u32(NfsConst.RPC_VERSION)
            w.u32(prog)
            w.u32(vers)
            w.u32(proc)
            if (authBody == null) {
                w.u32(NfsConst.AUTH_NONE)
                w.u32(0)
            } else {
                w.u32(NfsConst.AUTH_SYS)
                w.opaque(authBody)
            }
            // 应答校验：AUTH_NONE
            w.u32(NfsConst.AUTH_NONE)
            w.u32(0)
            val head = w.raw()
            return head + args
        }

        /**
         * 读取一条 record-marking 消息：支持分片，限制总大小防恶意大包。
         *
         * 2.3.5（审查 P1-1）：拆出「首字节」由调用方先读——管线 reader 用首字节超时
         * 区分「空闲等待（可安全重试）」与「record 中途失败（流已错位，必须判死）」。
         */
        fun readRecord(input: BufferedInputStream, maxBytes: Int): ByteArray {
            val b0 = input.read()
            if (b0 < 0) throw IOException("unexpected EOF in RPC header")
            return readRecordAfterFirstByte(input, b0, maxBytes)
        }

        /**
         * 从已经读到的 record 头第 1 个字节 [b0] 继续读完整条 record。
         *
         * 调用方（[PipelinedRpcConnection.readerLoop]）必须保证：一旦字节已从流里消费，
         * 中途任何 `SocketTimeoutException` / EOF 都不能重试读下一条 record，否则残余字节
         * 会被当成新的 record 头，协议流永久错位（2.3.5 / 审查 P1-1）。
         */
        fun readRecordAfterFirstByte(input: BufferedInputStream, b0: Int, maxBytes: Int): ByteArray {
            val b1 = readByteFully(input)
            val b2 = readByteFully(input)
            val b3 = readByteFully(input)
            val firstH = (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
            val firstLast = (firstH and 0x8000_0000.toInt()) != 0
            val firstLen = firstH and 0x7FFF_FFFF
            if (firstLen > maxBytes) throw recordTooLarge(firstLen, maxBytes)
            // 常见路径：TCP 上单分片整条记录。直接按长度分配并读满，不再经过
            // ByteArrayOutputStream + toByteArray() 的整包复制（READ 1MB 时省一份峰值）。
            if (firstLast) {
                val buf = ByteArray(firstLen)
                readFully(input, buf, 0, firstLen)
                return buf
            }
            // 慢路径（多分片）：只有这时才拼接，仍受 maxBytes 上限约束
            val out = ByteArrayOutputStream(maxOf(firstLen, 512))
            val chunk = ByteArray(8192)
            var h = firstH
            while (true) {
                val last = (h and 0x8000_0000.toInt()) != 0
                val len = h and 0x7FFF_FFFF
                if (len > maxBytes || out.size() + len > maxBytes) {
                    throw recordTooLarge(out.size() + len, maxBytes)
                }
                var left = len
                while (left > 0) {
                    val n = input.read(chunk, 0, minOf(left, chunk.size))
                    if (n < 0) throw IOException("unexpected EOF in RPC record")
                    out.write(chunk, 0, n)
                    left -= n
                }
                if (last) return out.toByteArray()
                h = readU32Fully(input)
            }
        }

        private fun recordTooLarge(size: Int, maxBytes: Int) = NfsException(
            "RPC record too large: $size > $maxBytes",
            text = text(TextId.NFS_BAD_REPLY, "record too large"),
        )

        private fun readFully(input: BufferedInputStream, dst: ByteArray, offset: Int, len: Int) {
            var got = 0
            while (got < len) {
                val n = input.read(dst, offset + got, len - got)
                if (n < 0) throw IOException("unexpected EOF in RPC record")
                got += n
            }
        }

        private fun readByteFully(input: BufferedInputStream): Int {
            val b = input.read()
            if (b < 0) throw IOException("unexpected EOF in RPC header")
            return b
        }

        private fun readU32Fully(input: BufferedInputStream): Int {
            val b0 = readByteFully(input)
            val b1 = readByteFully(input)
            val b2 = readByteFully(input)
            val b3 = readByteFully(input)
            return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
        }

        internal fun parseReply(
            reply: ByteArray,
            expectedXid: Int,
            prog: Int,
            vers: Int,
            proc: Int,
            opLabel: String,
        ): XdrReader {
            val r = XdrReader(reply)
            val id = r.u32()
            if (id != expectedXid) {
                throw NfsException(
                    "RPC xid mismatch: got $id expected $expectedXid",
                    text = text(TextId.NFS_BAD_REPLY, "xid mismatch"),
                )
            }
            if (r.u32() != NfsConst.MSG_REPLY) {
                throw NfsException(
                    "RPC message is not a reply",
                    text = text(TextId.NFS_BAD_REPLY, "not a reply"),
                )
            }
            when (r.u32()) {
                0 -> {
                    // MSG_ACCEPTED: 跳过 verifier
                    val verfFlavor = r.u32()
                    val verfLen = r.u32()
                    if (verfLen < 0 || verfLen > 400) throw badReply("bad verifier length $verfLen", opLabel)
                    r.skip(verfLen + ((4 - verfLen % 4) % 4))
                    if (verfFlavor < 0) throw badReply("bad verifier flavor", opLabel)
                    when (r.u32()) {
                        0 -> return r.restReader()
                        1 -> throw NfsException(
                            "RPC program $prog unavailable on server",
                            text = text(TextId.NFS_PORTMAP_NO_NFS, "$prog/$vers"),
                        )
                        2 -> throw NfsException(
                            "RPC program/version mismatch: server low=${r.u32()} high=${r.u32()}",
                            text = text(TextId.NFS_BAD_REPLY, "program version mismatch"),
                        )
                        3 -> throw NfsException(
                            "RPC procedure $proc unavailable on program $prog",
                            text = text(TextId.NFS_BAD_REPLY, "procedure $proc unavailable"),
                        )
                        4 -> throw NfsException(
                            "RPC garbage arguments for $opLabel",
                            text = text(TextId.NFS_BAD_REPLY, "garbage arguments"),
                        )
                        else -> throw NfsException(
                            "RPC system error for $opLabel",
                            text = text(TextId.NFS_BAD_REPLY, "system error"),
                        )
                    }
                }
                1 -> {
                    val reject = r.u32()
                    val detail = if (reject == 0) {
                        val low = r.u32()
                        val high = r.u32()
                        "version mismatch (server $low-$high, client ${NfsConst.RPC_VERSION})"
                    } else {
                        "auth error ${r.u32()}"
                    }
                    throw NfsException(
                        "RPC call rejected: $detail",
                        text = text(TextId.NFS_BAD_REPLY, detail),
                    )
                }
                else -> throw badReply("unknown reply_stat", opLabel)
            }
        }

        private fun badReply(detail: String, op: String) = NfsException(
            "bad RPC reply ($op): $detail",
            text = text(TextId.NFS_BAD_REPLY, detail),
        )

        /**
         * 向 rpcbind/portmapper 查询某程序/TCP 的端口。
         *
         * TCP 111 优先；某些 NAS 只放行/只监听 UDP 111（或只开了 UDP 的 rpcbind），
         * 所以失败再走一次 UDP 查询。返回 0 表示 rpcbind 可达但没有登记该程序。
         */
        fun portmapperGetPort(
            host: String,
            prog: Int,
            vers: Int,
            pmapPort: Int,
            connectTimeoutMs: Int,
        ): Int {
            var tcpReachable = false
            var tcpError: Exception? = null
            if (pmapPort > 0) {
                try {
                    RpcConnection.open(host, pmapPort, connectTimeoutMs, PMAP_TIMEOUT_MS, "rpcbind").use { conn ->
                        val args = XdrWriter().apply {
                            u32(prog)
                            u32(vers)
                            u32(NfsConst.IPPROTO_TCP)
                            u32(0)
                        }.raw()
                        val r = conn.call(
                            NfsConst.PROG_PORTMAP,
                            NfsConst.VERS_PORTMAP,
                            NfsConst.PROC_GETPORT,
                            null,
                            args,
                            maxReplyBytes = 4096,
                            opLabel = "rpcbind GETPORT",
                        )
                        val port = r.u32()
                        tcpReachable = true
                        if (port > 0) return port
                    }
                } catch (e: NfsException) {
                    // 已连上但协议错误：继续尝试 UDP 或报错；连接失败也记录
                    tcpError = e
                }
            }
            // UDP rpcbind 兜底
            val udp = runCatching { portmapperUdp(host, prog, vers, pmapPort, PMAP_TIMEOUT_MS) }.getOrNull()
            if (udp != null) {
                if (udp > 0) return udp
                tcpReachable = true
            }
            if (tcpReachable) return 0
            throw NfsException(
                "rpcbind $host:$pmapPort unreachable: ${tcpError?.message ?: "no response"}",
                tcpError,
                text = text(TextId.NFS_RPCBIND_FAILED, "$host:$pmapPort"),
            )
        }

        private fun portmapperUdp(
            host: String,
            prog: Int,
            vers: Int,
            pmapPort: Int,
            timeoutMs: Int,
        ): Int? {
            if (pmapPort <= 0) return null
            val address = InetAddress.getByName(host)
            val args = XdrWriter().apply {
                u32(prog)
                u32(vers)
                u32(NfsConst.IPPROTO_TCP)
                u32(0)
            }.raw()
            val id = (System.nanoTime() and 0x3FFF_FFFF).toInt().coerceAtLeast(1)
            val message = buildCallMessage(
                id,
                NfsConst.PROG_PORTMAP,
                NfsConst.VERS_PORTMAP,
                NfsConst.PROC_GETPORT,
                null,
                args,
            )
            DatagramSocket().use { socket ->
                socket.soTimeout = timeoutMs
                socket.send(DatagramPacket(message, message.size, address, pmapPort))
                val buf = ByteArray(2048)
                val packet = DatagramPacket(buf, buf.size)
                socket.receive(packet)
                val body = buf.copyOf(packet.length)
                val r = parseUdpReply(body, id)
                return r.u32()
            }
        }

        private fun parseUdpReply(reply: ByteArray, expectedXid: Int): XdrReader {
            val r = XdrReader(reply)
            if (r.u32() != expectedXid) {
                throw NfsException(
                    "UDP rpcbind xid mismatch",
                    text = text(TextId.NFS_BAD_REPLY, "xid mismatch"),
                )
            }
            if (r.u32() != NfsConst.MSG_REPLY) {
                throw NfsException(
                    "UDP rpcbind reply type invalid",
                    text = text(TextId.NFS_BAD_REPLY, "not a reply"),
                )
            }
            if (r.u32() != 0) {
                throw NfsException(
                    "UDP rpcbind rejected",
                    text = text(TextId.NFS_BAD_REPLY, "call rejected"),
                )
            }
            val flavor = r.u32()
            val len = r.u32()
            if (len < 0 || len > 400) throw NfsException("bad verifier", text = text(TextId.NFS_BAD_REPLY, "verifier"))
            r.skip(len + ((4 - len % 4) % 4))
            val accept = r.u32()
            if (accept != 0) {
                throw NfsException(
                    "UDP rpcbind accept_stat $accept (flavor $flavor)",
                    text = text(TextId.NFS_BAD_REPLY, "accept_stat $accept"),
                )
            }
            return r.restReader()
        }

        const val PMAP_PORT = 111
        const val PMAP_TIMEOUT_MS = 5_000
    }
}

/**
 * 管线化 RPC 连接（L2）：收发分离 + xid 多路复用。
 *
 * 与串行 [RpcConnection] 的区别：后者把「写请求→读应答」整段锁在对象锁里，一个连接
 * 同时只有一个在途请求，每个 READ 都要干等一个 RTT。本类把收发拆开：
 * - **写端**：[writeLock] 只保护 record 头 + body 的字节写出，写完立刻 flush 放手；
 * - **读端**：单条 [reader] 线程循环 [readRecord]，从应答前 4 字节取 xid，从 [pending]
 *   取出等待者并 complete，乱序应答天然支持；
 * - **调用方**：分配 xid、注册 [pending]、等 future，最多 [maxInFlight] 个同时在途。
 *
 * 风险与对策（对应规划里 L2 的三条）：
 * 1. xid 错配：注册表的 key 就是应答里的 xid，一一对应；不匹配的应答直接丢弃。
 * 2. 超时后迟到响应污染：超时只 `pending.remove(xid)` 作废该 future，连接仍可用；
 *    迟到的应答到达时查不到 xid，被 reader 丢弃，不会误配给后续请求。
 * 3. 连接重建竞态：[close] 保留 2.2.29 原子语义——不抢任何锁，CAS 关闭态后直接关
 *    socket 唤醒阻塞读，再把所有等待者以 NFS_CLOSED 唤醒；[isOpen] 立刻返回 false。
 *
 * 关闭/超时绝不等对象锁：这是 2.2.29 修过的阻塞 bug，管线场景等待者更多，更不能回退。
 */
internal class PipelinedRpcConnection(
    private val socket: Socket,
    private val readTimeoutMs: Int,
    private val maxInFlight: Int,
    /** 在途名额排队等待上限（2.3.8 / 审查 P2-4）；实际等待取 min(readTimeoutMs, queueTimeoutMs) */
    private val queueTimeoutMs: Int = QUEUE_TIMEOUT_MS,
) : RpcTransport {

    private val input = BufferedInputStream(socket.getInputStream())
    private val output = BufferedOutputStream(socket.getOutputStream())
    private val xid = AtomicInteger((System.nanoTime() and 0x3FFF_FFFF).toInt().coerceAtLeast(1))

    /** 写端独立锁：只保护 record 字节写出，与读端/关闭完全解耦 */
    private val writeLock = Any()
    /** 在途请求表：xid → 等待者。应答按 xid 精确分发，不依赖到达顺序 */
    private val pending = ConcurrentHashMap<Int, PendingCall>()
    /** 在途上限：从 2 起步，避免把 NAS 打爆（WebDAV 已实测 1 路才稳，NFS 保守） */
    private val inFlight = Semaphore(maxInFlight.coerceAtLeast(1))
    private val broken = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    @Volatile
    private var readerThread: Thread? = null

    private class PendingCall(
        val future: CompletableFuture<ByteArray>,
        val prog: Int,
        val vers: Int,
        val proc: Int,
        val opLabel: String,
    )

    init {
        val t = Thread({ readerLoop() }, "nfs-rpc-reader").apply { isDaemon = true }
        readerThread = t
        t.start()
    }

    override fun call(
        prog: Int,
        vers: Int,
        proc: Int,
        authBody: ByteArray?,
        args: ByteArray,
        maxReplyBytes: Int,
        opLabel: String,
    ): XdrReader {
        val handle = submit(prog, vers, proc, authBody, args, maxReplyBytes, opLabel, waitSlot = true)
            ?: throw NfsException(
                "$opLabel async submit unavailable",
                text = text(TextId.NFS_IO_FAILED, opLabel, "no async handle"),
            )
        return handle.await()
    }

    /**
     * 2.3.11（F-26）：把原 `call()` 拆成「提交（拿名额 + 写请求 + 注册 xid）→ 返回句柄」，
     * 等待应答与解析放到 [PendingReply.await]。这样调用方可以先发下一块 READ 再等当前块。
     */
    override fun submit(
        prog: Int,
        vers: Int,
        proc: Int,
        authBody: ByteArray?,
        args: ByteArray,
        maxReplyBytes: Int,
        opLabel: String,
        waitSlot: Boolean,
    ): RpcCallHandle? {
        if (closed.get() || broken.get()) throw closedError()

        // 在途上限：拿不到名额的调用在此排队（可中断），不占 socket 资源。
        // 2.3.8（审查 P2-4）：排队超时单独限制在 queueTimeoutMs（≤5s），不能在名额上白等
        // 完整 readTimeout（30s）——名额里只要有一路慢 READ，其它扫描调用会成串干等。
        val queueWaitMs = minOf(readTimeoutMs, queueTimeoutMs).coerceAtLeast(1)
        val acquired = try {
            if (waitSlot) {
                inFlight.tryAcquire(queueWaitMs.toLong(), TimeUnit.MILLISECONDS)
            } else {
                inFlight.tryAcquire()
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("$opLabel interrupted while waiting for an in-flight slot")
        }
        if (!acquired) {
            if (!waitSlot) return null
            throw NfsException(
                "$opLabel no in-flight slot after ${queueWaitMs}ms",
                text = text(TextId.NFS_TIMEOUT, queueWaitMs, opLabel),
            )
        }

        var id = 0
        val future = CompletableFuture<ByteArray>()
        try {
            if (closed.get() || broken.get()) throw closedError()
            id = nextXid()
            pending[id] = PendingCall(future, prog, vers, proc, opLabel)

            val message = RpcConnection.buildCallMessage(id, prog, vers, proc, authBody, args)
            try {
                synchronized(writeLock) {
                    if (closed.get() || broken.get()) throw closedError()
                    val header = (0x8000_0000.toInt()) or message.size
                    output.write((header ushr 24) and 0xFF)
                    output.write((header ushr 16) and 0xFF)
                    output.write((header ushr 8) and 0xFF)
                    output.write(header and 0xFF)
                    output.write(message)
                    output.flush()
                }
            } catch (e: NfsException) {
                throw e
            } catch (e: IOException) {
                // 2.3.8（审查 P2-4）：写路径失败（close 并发关 socket / 对端 RST）时协议流可能
                // 只写了半条 record，连接不可复用——判死唤醒其他等待者，并统一包装成带用户
                // 文案的 NfsException，避免裸 IOException 绕过上层的重试/降级判断。
                val err = NfsException(
                    "$opLabel write failed: ${e.message ?: e.javaClass.simpleName}",
                    e,
                    text = text(TextId.NFS_IO_FAILED, opLabel, e.message ?: e.javaClass.simpleName),
                )
                breakAndFailAll(err)
                throw err
            }
            return PendingReply(id, future, prog, vers, proc, opLabel, maxReplyBytes)
        } catch (t: Throwable) {
            if (id != 0) pending.remove(id)
            inFlight.release()
            throw t
        }
    }

    /**
     * 2.3.11（F-26）：已提交调用的待取应答。超时/中断/解析失败沿用原 `call()` 语义，
     * 并在结束时释放名额；[cancel] 与 `await` 共用幂等的名额归还逻辑。
     */
    private inner class PendingReply(
        private val id: Int,
        private val future: CompletableFuture<ByteArray>,
        private val prog: Int,
        private val vers: Int,
        private val proc: Int,
        private val opLabel: String,
        private val maxReplyBytes: Int,
    ) : RpcCallHandle {
        private val consumed = AtomicBoolean(false)
        private val released = AtomicBoolean(false)

        private fun releaseSlot() {
            if (released.compareAndSet(false, true)) {
                pending.remove(id)
                inFlight.release()
            }
        }

        override fun await(): XdrReader {
            if (!consumed.compareAndSet(false, true)) {
                throw IllegalStateException("RPC call $opLabel already awaited or cancelled")
            }
            try {
                val reply = try {
                    future.get(readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
                } catch (e: java.util.concurrent.TimeoutException) {
                    // 只作废本请求：迟到的应答到达时查不到 xid，会被 reader 丢弃
                    throw NfsException(
                        "$opLabel timeout after ${readTimeoutMs}ms",
                        e,
                        text = text(TextId.NFS_TIMEOUT, readTimeoutMs, opLabel),
                    )
                } catch (e: java.util.concurrent.ExecutionException) {
                    val cause = e.cause
                    if (cause is NfsException) throw cause
                    throw NfsException(
                        "$opLabel failed: ${cause?.message ?: e.javaClass.simpleName}",
                        e,
                        text = text(TextId.NFS_IO_FAILED, opLabel, cause?.message ?: e.javaClass.simpleName),
                    )
                } catch (e: InterruptedException) {
                    // 2.3.8（审查 P2-4）：取消/中断不是「连接关闭」——恢复中断标志并抛
                    // CancellationException，让上层区分取消与故障；连接仍可用，只作废本请求。
                    Thread.currentThread().interrupt()
                    throw CancellationException("$opLabel interrupted while waiting for reply")
                }

                if (reply.size > maxReplyBytes) {
                    throw NfsException(
                        "RPC record too large: ${reply.size} > $maxReplyBytes",
                        text = text(TextId.NFS_BAD_REPLY, "record too large"),
                    )
                }
                return RpcConnection.parseReply(reply, id, prog, vers, proc, opLabel)
            } finally {
                releaseSlot()
            }
        }

        override fun cancel() {
            // 只放弃「尚未被 await 消费」的句柄：若另一线程已开始 await，不抢走它的待收应答
            if (consumed.compareAndSet(false, true)) releaseSlot()
        }
    }

    /**
     * 单 reader 线程：读一条完整 record → 取 xid → 精确分发；不解析业务内容。
     *
     * 2.3.5（审查 P1-1）：record 中途超时不能当成空闲超时继续循环。
     * `readRecord` 先读 4 字节 record 头再读 body，`soTimeout` 是**单次 read 调用**的超时：
     * 若服务端发了头/半个 body 后静默，超时发生时流里已经消费掉半条 record，继续 `readRecord`
     * 会把残余字节当新 record 头解析 → 协议流永久错位。这里把首字节读取单独拿出来：
     * - 首字节**读到之前**超时 = 空闲等待，一个字节都没消费，可以安全 `continue`；
     * - 首字节读到之后，后续任意读取失败（超时/EOF/IO）都判连接不可恢复并唤醒全部等待者。
     */
    private fun readerLoop() {
        while (!closed.get() && !broken.get()) {
            // 1) 空闲等待：读 record 头第 1 个字节；超时可安全重试
            val first = try {
                input.read()
            } catch (e: SocketTimeoutException) {
                continue
            } catch (e: IOException) {
                if (closed.get()) return
                breakAndFailAll(
                    NfsException(
                        "NFS RPC reader io error: ${e.message ?: e.javaClass.simpleName}",
                        e,
                        text = text(TextId.NFS_IO_FAILED, "reader", e.message ?: e.javaClass.simpleName),
                    ),
                )
                return
            }
            if (first < 0) {
                if (closed.get()) return
                breakAndFailAll(
                    NfsException(
                        "NFS RPC reader EOF",
                        text = text(TextId.NFS_IO_FAILED, "reader", "EOF"),
                    ),
                )
                return
            }

            // 2) 首字节已消费：读取剩余 record；任何失败都意味着流可能已错位 → 判死
            val reply = try {
                RpcConnection.readRecordAfterFirstByte(input, first, RpcConnection.MAX_REPLY_BYTES)
            } catch (e: SocketTimeoutException) {
                if (closed.get()) return
                breakAndFailAll(
                    NfsException(
                        "NFS RPC reader timeout mid-record: ${e.message ?: e.javaClass.simpleName}",
                        e,
                        text = text(TextId.NFS_IO_FAILED, "reader", "mid-record timeout"),
                    ),
                )
                return
            } catch (e: IOException) {
                if (closed.get()) return
                breakAndFailAll(
                    NfsException(
                        "NFS RPC reader io error: ${e.message ?: e.javaClass.simpleName}",
                        e,
                        text = text(TextId.NFS_IO_FAILED, "reader", e.message ?: e.javaClass.simpleName),
                    ),
                )
                return
            } catch (e: Throwable) {
                if (closed.get()) return
                breakAndFailAll(NfsException("NFS RPC reader crashed: ${e.message}", e))
                return
            }

            // 3) 分发（不解析业务内容）
            try {
                if (reply.size < 4) {
                    breakAndFailAll(NfsException("RPC reply too short", text = text(TextId.NFS_BAD_REPLY, "short reply")))
                    return
                }
                val id = ((reply[0].toInt() and 0xFF) shl 24) or
                    ((reply[1].toInt() and 0xFF) shl 16) or
                    ((reply[2].toInt() and 0xFF) shl 8) or
                    (reply[3].toInt() and 0xFF)
                val call = pending.remove(id)
                if (call == null) {
                    // 超时作废后的迟到应答 / 未知 xid：丢弃，绝不误配给别的请求
                    continue
                }
                call.future.complete(reply)
            } catch (e: Throwable) {
                if (closed.get()) return
                breakAndFailAll(NfsException("NFS RPC reader crashed: ${e.message}", e))
                return
            }
        }
    }

    /** 连接不可恢复：标记 broken、关 socket、唤醒所有等待者。 */
    private fun breakAndFailAll(cause: NfsException) {
        if (!broken.compareAndSet(false, true)) return
        runCatching { socket.close() }
        val err = NfsException(cause.message ?: "NFS broken", cause, text = cause.text)
        for (call in pending.values) call.future.completeExceptionally(err)
        pending.clear()
    }

    override fun isOpen(): Boolean =
        !closed.get() && !broken.get() && socket.isConnected && !socket.isClosed

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        broken.set(true)
        // 2.2.29 语义：不抢任何锁，直接关 socket 立即唤醒阻塞的 reader
        runCatching { socket.close() }
        runCatching { input.close() }
        runCatching { output.close() }
        val err = closedError()
        for (call in pending.values) call.future.completeExceptionally(err)
        pending.clear()
    }

    private fun nextXid(): Int = xid.updateAndGet { if (it == 0x7FFF_FFFF || it == 0) 1 else it + 1 }

    private fun closedError() = NfsException("NFS connection closed", text = text(TextId.NFS_CLOSED))

    companion object {
        /**
         * 默认在途上限（2.3.8 / 审查 P2-4）：2 → 4。
         * 扫描并发通常是 4 路，2 路在途会让 GETATTR/LOOKUP 在信号量上排队；放宽到 4 才吃得下。
         */
        const val DEFAULT_MAX_IN_FLIGHT = 4

        /** 在途名额排队等待上限（2.3.8 / 审查 P2-4）：与 30s 读超时解耦的独立短超时 */
        const val QUEUE_TIMEOUT_MS = 5_000

        fun open(
            host: String,
            port: Int,
            connectTimeoutMs: Int,
            readTimeoutMs: Int,
            label: String,
            maxInFlight: Int = DEFAULT_MAX_IN_FLIGHT,
            queueTimeoutMs: Int = QUEUE_TIMEOUT_MS,
        ): PipelinedRpcConnection {
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.soTimeout = readTimeoutMs
                socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
                return PipelinedRpcConnection(socket, readTimeoutMs, maxInFlight, queueTimeoutMs)
            } catch (e: Exception) {
                runCatching { socket.close() }
                throw NfsException(
                    "connect $label $host:$port failed: ${e.message ?: e.javaClass.simpleName}",
                    e,
                    text = text(TextId.NFS_CONNECT_FAILED, host, port),
                )
            }
        }
    }
}

/** AUTH_SYS 凭证体：stamp + 机器名 + uid/gid + 附加组空表。 */
internal fun buildAuthSys(uid: Int, gid: Int): ByteArray = XdrWriter(64).apply {
    u32(0)
    string("eleventv")
    u32(uid)
    u32(gid)
    u32(0)
}.raw()
