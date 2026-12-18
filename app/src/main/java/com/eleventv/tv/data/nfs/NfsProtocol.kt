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

/** 一次已建立的 TCP RPC 连接（ONC record marking）。同一连接上的调用用对象锁串行。 */
internal class RpcConnection(
    private val socket: Socket,
    private val readTimeoutMs: Int,
) : Closeable {

    private val input = BufferedInputStream(socket.getInputStream())
    private val output = BufferedOutputStream(socket.getOutputStream())
    private val xid = AtomicInteger((System.nanoTime() and 0x3FFF_FFFF).toInt().coerceAtLeast(1))
    // 关闭态用原子量：close() 可能在任意线程（播放器释放、扫描取消）调用，
    // 不能再和 call() 抢同一把对象锁，否则阻塞在 socket 读上的调用会把 close() 卡到超时
    private val broken = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    fun call(
        prog: Int,
        vers: Int,
        proc: Int,
        authBody: ByteArray?,
        args: ByteArray,
        maxReplyBytes: Int = MAX_REPLY_BYTES,
        opLabel: String = "rpc($prog/$proc)",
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

    fun isOpen(): Boolean =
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

        /** 读取一条 record-marking 消息：支持分片，限制总大小防恶意大包。 */
        fun readRecord(input: BufferedInputStream, maxBytes: Int): ByteArray {
            val firstH = readU32Fully(input)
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

        private fun readU32Fully(input: BufferedInputStream): Int {
            val b0 = input.read()
            val b1 = input.read()
            val b2 = input.read()
            val b3 = input.read()
            if (b0 < 0 || b1 < 0 || b2 < 0 || b3 < 0) throw IOException("unexpected EOF in RPC header")
            return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
        }

        private fun parseReply(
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

/** AUTH_SYS 凭证体：stamp + 机器名 + uid/gid + 附加组空表。 */
internal fun buildAuthSys(uid: Int, gid: Int): ByteArray = XdrWriter(64).apply {
    u32(0)
    string("eleventv")
    u32(uid)
    u32(gid)
    u32(0)
}.raw()
