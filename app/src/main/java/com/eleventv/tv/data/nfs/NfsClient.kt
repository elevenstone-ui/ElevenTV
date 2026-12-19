package com.eleventv.tv.data.nfs

import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.data.model.TextId
import com.eleventv.tv.data.model.text
import com.eleventv.tv.data.scan.FilenameParser
import com.eleventv.tv.data.storage.RemoteEntry
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 一个导出路径的 NFSv3 会话。
 *
 * ## 协议范围
 *
 * 只实现 NFSv3（TCP）：`rpcbind(111)` 查 mountd/NFS 端口 → mountd `MNT` 拿导出根文件句柄
 * → NFS 程序的 GETATTR / LOOKUP / READ / WRITE / CREATE / SETATTR / READDIRPLUS / READDIR /
 * FSINFO / COMMIT。NFSv4 的伪文件系统、复合操作与 OPEN/CLOSE 状态机完全不同，不做。
 *
 * 选择 v3 的原因：群晖 / 威联通 / TrueNAS / Unraid 开启「NFS」时都同时支持 v3，且 NFSv3
 * 的文件模型（无状态句柄 + 路径 LOOKUP）与现有 `RemoteStorage` 的「相对路径列目录/读小文件」
 * 天然对应；v4 必须维护 clientid/seqid 状态，对只读媒体库没有收益。
 *
 * ## 认证
 *
 * NFS 没有密码认证：导出权限由 NAS 按来源 IP 决定，身份靠 AUTH_SYS 里声明的 uid/gid
 * （`SmbServer.nfsUid/nfsGid`，默认 1000）。界面里的用户名/密码对 NFS 无效。
 *
 * ## 路径与句柄
 *
 * 客户端维护 `相对路径 → 文件句柄` 缓存（每层 LOOKUP 一次，之后同目录的文件读取不再逐级
 * 解析）。STALE（导出被重新挂载/服务器重启）时清空缓存重解析一次；根句柄本身失效只能
 * 重连（由调用方重试）。
 */
class NfsClient private constructor(
    private val mountConn: RpcTransport,
    private val nfsConn: RpcTransport,
    private val authSys: ByteArray,
    private val rootFh: ByteArray,
    private val readMax: Int,
    private val writeMax: Int,
) : Closeable {

    private val closed = AtomicBoolean(false)

    /** 相对路径（去首尾斜杠）→ 文件句柄。最多 [MAX_CACHED_HANDLES] 条，满后清空重来 */
    private val fhCache = ConcurrentHashMap<String, ByteArray>()

    init {
        fhCache[""] = rootFh
    }

    /** 列出目录；[path] 是导出内相对路径，空串表示导出根。 */
    fun list(path: String): List<RemoteEntry> {
        ensureOpen()
        val dirFh = resolve(path)
        return try {
            listReaddirPlus(dirFh, path)
        } catch (e: NfsException) {
            // 少数老实现没做 READDIRPLUS：退回 READDIR，再逐个 LOOKUP 取属性
            if (e.nfsStatus == NfsConst.ERR_NOTSUPP) {
                listViaReaddir(dirFh, path)
            } else {
                throw e
            }
        }
    }

    /** 读取整个文件（NFO 等小文件）；超过 [maxBytes] 直接拒绝，避免拉爆内存。 */
    fun readSmall(path: String, maxBytes: Int): ByteArray {
        ensureOpen()
        val fh = resolve(path)
        val attr = getattr(fh)
        if (attr.type == FAttr.TYPE_DIR) {
            throw NfsException(
                "READ $path is a directory",
                text = text(TextId.NFS_IS_DIR, displayPath(path)),
            )
        }
        if (attr.size > maxBytes) {
            throw NfsException(
                "file too large: ${attr.size} > $maxBytes",
                text = text(TextId.NFS_TOO_LARGE),
            )
        }
        val size = attr.size.coerceAtLeast(0).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        if (size == 0) return ByteArray(0)
        val out = ByteArray(size)
        var got = 0
        while (got < size) {
            val n = readInto(fh, got.toLong(), out, got, size - got)
            if (n <= 0) break
            got += n
        }
        return if (got == size) out else out.copyOf(got)
    }

    /** 打开文件用于随机读取（播放、测速）。NFSv3 无 OPEN 状态，只需要句柄与大小。 */
    fun openFile(path: String): NfsFile {
        ensureOpen()
        val fh = resolve(path)
        val attr = getattr(fh)
        if (attr.type == FAttr.TYPE_DIR) {
            throw NfsException(
                "open $path is a directory",
                text = text(TextId.NFS_IS_DIR, displayPath(path)),
            )
        }
        return NfsFile(this, fh, attr.size)
    }

    /**
     * 覆盖写入小文件（NFO 导出）。
     *
     * 流程：LOOKUP 找现有文件；没有就 CREATE(GUARDED)；SETATTR 截断为 0；分块 WRITE；
     * 服务器若把数据标成 UNSTABLE/DATA_SYNC，再 COMMIT。任何一步失败都抛 [NfsException]。
     */
    fun writeFile(path: String, bytes: ByteArray) {
        ensureOpen()
        val comps = NfsPaths.relativeComponents(path)
            ?: throw badPath(path)
        if (comps.isEmpty()) {
            throw NfsException("cannot write root", text = text(TextId.NFS_IS_DIR, displayPath(path)))
        }
        val parentPath = comps.dropLast(1).joinToString("/")
        val name = comps.last()
        val dirFh = resolve(parentPath)

        var fh: ByteArray? = findChildFh(dirFh, name)
        if (fh == null) {
            try {
                fh = createFile(dirFh, name)
            } catch (e: NfsException) {
                if (e.nfsStatus == NfsConst.ERR_EXIST) {
                    fh = findChildFh(dirFh, name)
                        ?: throw statusError("WRITE", displayPath(path), NfsConst.ERR_NOENT)
                } else {
                    throw e
                }
            }
        }
        val fileFh: ByteArray = fh
        cacheFh(childKey(parentPath, name), fileFh)

        // 截断旧内容：不做这一步，新 NFO 比旧 NFO 短时尾部会残留旧字节
        setattrSize(fileFh, 0L, path)

        var offset = 0
        var needCommit = false
        while (offset < bytes.size) {
            val chunk = minOf(writeMax, bytes.size - offset)
            val data = bytes.copyOfRange(offset, offset + chunk)
            val w = XdrWriter(chunk + 96).apply {
                opaque(fileFh)
                u64(offset.toLong())
                u32(chunk)
                u32(STABLE_FILE_SYNC)
                opaque(data)
            }
            val r = nfsCall(NfsConst.PROC_WRITE, w.raw(), "WRITE ${displayPath(path)}")
            val status = r.u32()
            if (status != NfsConst.OK) throw statusError("WRITE", displayPath(path), status)
            skipWccData(r)
            val written = r.u32()
            val committed = r.u32()
            r.skip(8) // writeverf3
            if (written <= 0) {
                throw NfsException(
                    "WRITE returned count=0",
                    text = text(TextId.NFS_IO_FAILED, "WRITE", "count=0"),
                )
            }
            if (written > chunk) {
                throw badReply("WRITE count=$written > requested $chunk")
            }
            if (committed != STABLE_FILE_SYNC) needCommit = true
            offset += written
        }
        if (needCommit) commit(fileFh, bytes.size, path)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // 2.3.5（审查 P1-3 / 2.2.37 P1-4）：不再发 UMNT。
        // UMNT 只是通知，NFSv3 无状态、服务端会在超时后自行清理；而半死连接（NAS 断电但
        // TCP 未 RST）下在 mountConn 上等 UMNT 应答会阻塞满整个 ioTimeoutMs（30s）——
        // 扫描 finally 的 NfsStorage.use 与播放器退出线程都会被卡住。直接关两条连接。
        runCatching { mountConn.close() }
        runCatching { nfsConn.close() }
        fhCache.clear()
    }

    // ---------------- 文件句柄解析 ----------------

    private fun resolve(path: String): ByteArray {
        val comps = NfsPaths.relativeComponents(path) ?: throw badPath(path)
        if (comps.isEmpty()) return rootFh
        return try {
            resolveLoop(comps)
        } catch (e: NfsException) {
            if (!e.stale) throw e
            // 句柄过期：清缓存重新逐级 LOOKUP 一次；仍过期就交给上层重连
            invalidateCache()
            resolveLoop(comps)
        }
    }

    private fun resolveLoop(comps: List<String>): ByteArray {
        var cur = rootFh
        var prefix = ""
        for (name in comps) {
            prefix = if (prefix.isEmpty()) name else "$prefix/$name"
            val cached = fhCache[prefix]
            if (cached != null) {
                cur = cached
                continue
            }
            val looked = lookup(cur, name, displayPath(prefix))
            cur = looked.first
            cacheFh(prefix, cur)
        }
        return cur
    }

    private fun invalidateCache() {
        fhCache.clear()
        fhCache[""] = rootFh
    }

    private fun cacheFh(key: String, fh: ByteArray) {
        if (fhCache.size >= MAX_CACHED_HANDLES) invalidateCache()
        fhCache[key] = fh
    }

    private fun childKey(parentPath: String, name: String): String =
        if (parentPath.isEmpty()) name else "$parentPath/$name"

    private fun findChildFh(dirFh: ByteArray, name: String): ByteArray? =
        try {
            lookup(dirFh, name, name).first
        } catch (e: NfsException) {
            if (e.notFound) null else throw e
        }

    // ---------------- 目录列表 ----------------

    private fun listReaddirPlus(dirFh: ByteArray, path: String): List<RemoteEntry> {
        val out = ArrayList<RemoteEntry>()
        var cookie = 0L
        var verf = ByteArray(8)
        var total = 0
        while (true) {
            val w = XdrWriter(64).apply {
                opaque(dirFh)
                u64(cookie)
                fixed(verf)
                u32(READDIR_COUNT_HINT)
                u32(READDIR_MAXREPLY_HINT)
            }
            val r = nfsCall(NfsConst.PROC_READDIRPLUS, w.raw(), "READDIRPLUS ${displayPath(path)}")
            val status = r.u32()
            if (status != NfsConst.OK) throw statusError("READDIRPLUS", displayPath(path), status)
            readPostOpAttr(r)
            verf = r.fixed(8)

            var lastCookie = cookie
            var gotEntries = false
            while (true) {
                if (!r.bool()) break
                r.u64() // fileid（我们以路径为身份，不用它在客户端做缓存）
                val name = r.string(MAX_FILENAME_BYTES)
                val entryCookie = r.u64()
                val attr = readPostOpAttr(r)
                val childFh = if (r.bool()) r.opaque(128) else null
                lastCookie = entryCookie
                gotEntries = true
                if (name.isEmpty() || name == "." || name == "..") continue
                if (isUnsafeName(name)) continue
                // READDIRPLUS 已经随条目给了子句柄：直接缓存。
                // 旧逻辑只在 attr 为空时才用 childFh，正常带属性时把它丢掉了，
                // 后面读文件/进子目录还得再从父目录逐级 LOOKUP。
                if (childFh != null && childFh.isNotEmpty()) {
                    cacheFh(childKey(path, name), childFh)
                }
                val kind = statEntry(dirFh, path, name, attr, childFh) ?: continue
                out += toRemoteEntry(name, kind)
                total++
                if (total > MAX_DIR_ENTRIES) {
                    throw badReply("directory has too many entries (> $MAX_DIR_ENTRIES)")
                }
            }
            val eof = r.bool()
            if (eof || !gotEntries || lastCookie == cookie) break
            cookie = lastCookie
        }
        return out
    }

    /** READDIRPLUS 不可用时的退路：READDIR 拿名字和 cookie，再逐个 LOOKUP 取属性。 */
    private fun listViaReaddir(dirFh: ByteArray, path: String): List<RemoteEntry> {
        val out = ArrayList<RemoteEntry>()
        var cookie = 0L
        var verf = ByteArray(8)
        while (true) {
            val w = XdrWriter(64).apply {
                opaque(dirFh)
                u64(cookie)
                fixed(verf)
                u32(READDIR_MAXREPLY_HINT)
            }
            val r = nfsCall(NfsConst.PROC_READDIR, w.raw(), "READDIR ${displayPath(path)}")
            val status = r.u32()
            if (status != NfsConst.OK) throw statusError("READDIR", displayPath(path), status)
            readPostOpAttr(r)
            verf = r.fixed(8)

            val names = ArrayList<Pair<String, Long>>()
            while (true) {
                if (!r.bool()) break
                r.u64() // fileid
                val name = r.string(MAX_FILENAME_BYTES)
                val entryCookie = r.u64()
                if (name.isNotEmpty() && name != "." && name != ".." && !isUnsafeName(name)) {
                    names += name to entryCookie
                }
            }
            val eof = r.bool()

            var lastCookie = cookie
            for ((name, entryCookie) in names) {
                val looked = try {
                    lookup(dirFh, name, displayPath(childKey(path, name)))
                } catch (e: NfsException) {
                    if (e.notFound) continue
                    throw e
                }
                cacheFh(childKey(path, name), looked.first)
                val attr = looked.second ?: try {
                    getattr(looked.first)
                } catch (e: NfsException) {
                    if (e.notFound) continue
                    throw e
                }
                out += toRemoteEntry(name, attr)
                lastCookie = entryCookie
            }
            if (eof || names.isEmpty() || lastCookie == cookie) break
            cookie = lastCookie
        }
        return out
    }

    /** READDIRPLUS 没带属性时的兜底：用条目句柄 GETATTR，或父目录下重新 LOOKUP。 */
    private fun statEntry(
        dirFh: ByteArray,
        dirPath: String,
        name: String,
        attr: FAttr?,
        childFh: ByteArray?,
    ): FAttr? {
        if (attr != null) return attr
        if (childFh != null) {
            val a = try {
                getattr(childFh)
            } catch (e: NfsException) {
                if (e.notFound || e.stale) return null
                throw e
            }
            cacheFh(childKey(dirPath, name), childFh)
            return a
        }
        val looked = try {
            lookup(dirFh, name, displayPath(childKey(dirPath, name)))
        } catch (e: NfsException) {
            if (e.notFound) return null
            throw e
        }
        cacheFh(childKey(dirPath, name), looked.first)
        return looked.second ?: try {
            getattr(looked.first)
        } catch (e: NfsException) {
            if (e.notFound) return null
            throw e
        }
    }

    private fun toRemoteEntry(name: String, attr: FAttr): RemoteEntry = RemoteEntry(
        name = name,
        isDirectory = attr.type == FAttr.TYPE_DIR,
        sizeBytes = attr.size,
        modifiedAt = attr.mtimeMs,
        // NFSv3 没有 birthtime；ctime（inode 变化时间）最接近「这个文件什么时候进的库」
        createdAt = attr.ctimeMs,
    )

    // ---------------- NFSv3 操作 ----------------

    private fun lookup(dirFh: ByteArray, name: String, display: String): Pair<ByteArray, FAttr?> {
        val w = XdrWriter(64 + name.length).apply {
            opaque(dirFh)
            string(name)
        }
        val r = nfsCall(NfsConst.PROC_LOOKUP, w.raw(), "LOOKUP $display")
        val status = r.u32()
        if (status != NfsConst.OK) throw statusError("LOOKUP", display, status)
        val fh = r.opaque(128)
        if (fh.isEmpty()) throw badReply("LOOKUP returned empty file handle")
        val attr = readPostOpAttr(r)
        readPostOpAttr(r) // dir_attributes：不需要
        return fh to attr
    }

    private fun getattr(fh: ByteArray): FAttr {
        val w = XdrWriter(96).apply { opaque(fh) }
        val r = nfsCall(NfsConst.PROC_GETATTR, w.raw(), "GETATTR")
        val status = r.u32()
        if (status != NfsConst.OK) throw statusError("GETATTR", "", status)
        return readFAttr(r)
    }

    private fun createFile(dirFh: ByteArray, name: String): ByteArray {
        val w = XdrWriter(128 + name.length).apply {
            opaque(dirFh)
            string(name)
            u32(CREATE_GUARDED)
            // sattr3：只设权限 0644，其余不改（uid/gid 留给服务器按 AUTH_SYS 决定）
            bool(true)
            u32(0b110_100_100) // 0644
            bool(false) // uid
            bool(false) // gid
            bool(false) // size
            u32(TIME_DONT_CHANGE)
            u32(TIME_DONT_CHANGE)
        }
        val r = nfsCall(NfsConst.PROC_CREATE, w.raw(), "CREATE $name")
        val status = r.u32()
        if (status != NfsConst.OK) throw statusError("CREATE", name, status)
        val hasFh = r.bool()
        val fh = if (hasFh) r.opaque(128) else null
        readPostOpAttr(r)
        skipWccData(r)
        if (fh == null || fh.isEmpty()) throw badReply("CREATE returned no file handle")
        return fh
    }

    private fun setattrSize(fh: ByteArray, size: Long, path: String) {
        val w = XdrWriter(128).apply {
            opaque(fh)
            // sattr3：只改 size，其余字段 DONT_CHANGE（bool=false 表示不设置）
            bool(false) // mode
            bool(false) // uid
            bool(false) // gid
            bool(true)
            u64(size)
            u32(TIME_DONT_CHANGE)
            u32(TIME_DONT_CHANGE)
            bool(false) // guard
        }
        val r = nfsCall(NfsConst.PROC_SETATTR, w.raw(), "SETATTR ${displayPath(path)}")
        val status = r.u32()
        if (status != NfsConst.OK) throw statusError("SETATTR", displayPath(path), status)
        skipWccData(r)
    }

    private fun commit(fh: ByteArray, count: Int, path: String) {
        val w = XdrWriter(128).apply {
            opaque(fh)
            u64(0L)
            u32(count)
        }
        val r = nfsCall(NfsConst.PROC_COMMIT, w.raw(), "COMMIT ${displayPath(path)}")
        val status = r.u32()
        if (status != NfsConst.OK) throw statusError("COMMIT", displayPath(path), status)
        skipWccData(r)
        r.skip(8) // writeverf3
    }

    /**
     * 从 [fileOffset] 读至多 [length] 字节到 [target]，返回实际字节数。内部按 readMax 分块。
     *
     * 2.3.11（F-26）：跨块顺序读且传输支持异步提交（管线模式）时，走 [readIntoWithPrefetch]
     * 预发下一块；串行连接 / 单块读取仍走 [readIntoSerial]，行为与之前完全一致。
     */
    internal fun readInto(
        fh: ByteArray,
        fileOffset: Long,
        target: ByteArray,
        targetOffset: Int,
        length: Int,
    ): Int {
        ensureOpen()
        if (length <= 0) return 0
        if (length > readMax) {
            val first = submitRead(fh, fileOffset, readMax, waitSlot = true)
            if (first != null) {
                return readIntoWithPrefetch(fh, first, fileOffset, target, targetOffset, length)
            }
        }
        return readIntoSerial(fh, fileOffset, target, targetOffset, length)
    }

    /** 串行/同步路径：每块发 READ → 等应答 → 解析，语义与 2.3.10 一致。 */
    private fun readIntoSerial(
        fh: ByteArray,
        fileOffset: Long,
        target: ByteArray,
        targetOffset: Int,
        length: Int,
    ): Int {
        var filled = 0
        var eof = false
        while (filled < length && !eof) {
            val want = minOf(length - filled, readMax)
            val w = XdrWriter(128).apply {
                opaque(fh)
                u64(fileOffset + filled)
                u32(want)
            }
            val r = nfsCall(NfsConst.PROC_READ, w.raw(), "READ")
            val chunk = parseReadReply(
                r = r,
                target = target,
                dstOffset = targetOffset + filled,
                maxLen = length - filled,
                want = want,
                atOffset = fileOffset + filled,
            )
            if (chunk.bytes <= 0) break
            filled += chunk.bytes
            eof = chunk.eof
        }
        return filled
    }

    /**
     * 2.3.11（F-26）：管线模式下的单流预取。
     *
     * 在等第 N 块应答之前先把第 N+1 块发出（只预取 1 块、只尝试占用空闲名额
     * `waitSlot=false`，拿不到名额就不预取），把单流顺序读每块的「发请求 → 等应答」
     * 往返叠起来，同时不挤占并发扫描/播放的在途名额。
     *
     * 边界处理：
     * - 当前块 EOF / 已读够：预测发出的预取块 [RpcCallHandle.cancel] 作废（迟到应答被
     *   reader 按未知 xid 丢弃，连接保持可用）；
     * - 当前块短读且未 EOF：预取块按「满读」预测的偏移不可信，作废后从真实偏移重发；
     * - 任何异常：finally 注销仍挂着的句柄并归还名额。
     */
    private fun readIntoWithPrefetch(
        fh: ByteArray,
        first: RpcCallHandle,
        fileOffset: Long,
        target: ByteArray,
        targetOffset: Int,
        length: Int,
    ): Int {
        var filled = 0
        var eof = false
        var cur: RpcCallHandle? = first
        var curWant = readMax
        var curOff = fileOffset
        var pre: RpcCallHandle? = null
        var preWant = 0
        var preOff = 0L
        try {
            while (cur != null && filled < length && !eof) {
                val handle = cur
                cur = null
                // 预发下一块：预测当前块满读，偏移 = curOff + curWant
                if (filled + curWant < length) {
                    preWant = minOf(length - (filled + curWant), readMax)
                    preOff = curOff + curWant
                    pre = try {
                        submitRead(fh, preOff, preWant, waitSlot = false)
                    } catch (t: Throwable) {
                        // 预取提交失败（连接判死/关闭）时先归还当前块句柄名额再上抛
                        handle.cancel()
                        throw t
                    }
                }
                val chunk = parseReadReply(
                    r = handle.await(),
                    target = target,
                    dstOffset = targetOffset + filled,
                    maxLen = length - filled,
                    want = curWant,
                    atOffset = curOff,
                )
                if (chunk.bytes <= 0) {
                    pre?.cancel()
                    pre = null
                    break
                }
                filled += chunk.bytes
                eof = chunk.eof
                if (eof || filled >= length) {
                    pre?.cancel()
                    pre = null
                    break
                }
                if (chunk.bytes != curWant) {
                    // 短读且未 EOF：预取偏移是预测值不可信，作废后按真实偏移重发本块
                    pre?.cancel()
                    pre = null
                    val want = minOf(length - filled, readMax)
                    cur = submitRead(fh, fileOffset + filled, want, waitSlot = true)
                        ?: break
                    curWant = want
                    curOff = fileOffset + filled
                    continue
                }
                val next = pre
                if (next != null) {
                    pre = null
                    cur = next
                    curWant = preWant
                    curOff = preOff
                } else {
                    val want = minOf(length - filled, readMax)
                    cur = submitRead(fh, fileOffset + filled, want, waitSlot = true)
                        ?: break
                    curWant = want
                    curOff = fileOffset + filled
                }
            }
        } finally {
            cur?.cancel()
            pre?.cancel()
        }
        return filled
    }

    private class ReadChunk(val bytes: Int, val eof: Boolean)

    private fun parseReadReply(
        r: XdrReader,
        target: ByteArray,
        dstOffset: Int,
        maxLen: Int,
        want: Int,
        atOffset: Long,
    ): ReadChunk {
        val status = r.u32()
        if (status != NfsConst.OK) throw statusError("READ", "offset=$atOffset", status)
        readPostOpAttr(r) // file_attributes
        val count = r.u32()
        val eof = r.bool()
        if (count < 0 || count > want) {
            throw badReply("READ count=$count want=$want")
        }
        val n = minOf(count, maxLen)
        // 响应数据直接落进目标数组，不再先 opaque() 拷一份临时 ByteArray
        val dataLen = r.opaqueInto(
            dst = target,
            dstOffset = dstOffset,
            copyBytes = n,
            maxBytes = maxOf(want, readMax) + 16,
        )
        if (count > dataLen) {
            throw badReply("READ count=$count data=$dataLen")
        }
        return ReadChunk(n, eof)
    }

    private fun submitRead(
        fh: ByteArray,
        offset: Long,
        want: Int,
        waitSlot: Boolean,
    ): RpcCallHandle? {
        val w = XdrWriter(128).apply {
            opaque(fh)
            u64(offset)
            u32(want)
        }
        return nfsConn.submit(
            NfsConst.PROG_NFS,
            NfsConst.VERS_NFS,
            NfsConst.PROC_READ,
            authSys,
            w.raw(),
            opLabel = "READ",
            waitSlot = waitSlot,
        )
    }

    private fun nfsCall(proc: Int, args: ByteArray, label: String): XdrReader =
        nfsConn.call(
            NfsConst.PROG_NFS,
            NfsConst.VERS_NFS,
            proc,
            authSys,
            args,
            opLabel = label,
        )

    private fun ensureOpen() {
        if (closed.get()) {
            throw NfsException("NFS client closed", text = text(TextId.NFS_CLOSED))
        }
        if (!nfsConn.isOpen() || !mountConn.isOpen()) {
            throw NfsException("NFS connection closed", text = text(TextId.NFS_CLOSED))
        }
    }

    // ---------------- 属性与错误 ----------------

    private fun readPostOpAttr(r: XdrReader): FAttr? =
        if (r.bool()) readFAttr(r) else null

    private fun readFAttr(r: XdrReader): FAttr {
        val type = r.u32()
        val mode = r.u32()
        val nlink = r.u32()
        val uid = r.u32()
        val gid = r.u32()
        val size = r.u64()
        r.u64() // used
        r.u32()
        r.u32() // rdev
        r.u64() // fsid
        val fileId = r.u64()
        r.u32()
        r.u32() // atime
        val mtimeSec = r.u32U()
        val mtimeNsec = r.u32U()
        val ctimeSec = r.u32U()
        val ctimeNsec = r.u32U()
        return FAttr(
            type = type,
            mode = mode,
            nlink = nlink,
            uid = uid,
            gid = gid,
            size = size,
            fileId = fileId,
            mtimeMs = secNsecToMs(mtimeSec, mtimeNsec),
            ctimeMs = secNsecToMs(ctimeSec, ctimeNsec),
        )
    }

    /** wcc_data：pre_op_attr(wcc_attr) + post_op_attr(fattr3)，不参与业务逻辑但必须完整跳过 */
    private fun skipWccData(r: XdrReader) {
        if (r.bool()) {
            r.u64() // size
            r.u32()
            r.u32() // mtime
            r.u32()
            r.u32() // ctime
        }
        readPostOpAttr(r)
    }

    private fun secNsecToMs(sec: Long, nsec: Long): Long =
        if (sec <= 0) 0L else sec * 1000L + nsec / 1_000_000L

    private fun statusError(op: String, target: String, status: Int): NfsException {
        val label = if (target.isEmpty()) op else "$op $target"
        val shown = target.ifEmpty { op }
        return when (status) {
            NfsConst.ERR_NOENT -> NfsException(
                "$op NOENT: $target",
                notFound = true,
                text = text(TextId.NFS_NOT_FOUND, shown),
                nfsStatus = status,
            )
            NfsConst.ERR_ACCES, NfsConst.ERR_PERM -> NfsException(
                "$op $status: $target",
                text = text(TextId.NFS_ACCESS_DENIED, shown),
                nfsStatus = status,
            )
            NfsConst.ERR_ISDIR -> NfsException(
                "$op ISDIR: $target",
                text = text(TextId.NFS_IS_DIR, shown),
                nfsStatus = status,
            )
            NfsConst.ERR_NOTDIR -> NfsException(
                "$op NOTDIR: $target",
                text = text(TextId.NFS_NOT_DIR, shown),
                nfsStatus = status,
            )
            NfsConst.ERR_STALE -> NfsException(
                "$op STALE: $label",
                stale = true,
                text = text(TextId.NFS_STALE),
                nfsStatus = status,
            )
            else -> NfsException(
                "$op failed: $label status=$status (${statusName(status)})",
                text = text(TextId.NFS_IO_FAILED, op, statusName(status)),
                nfsStatus = status,
            )
        }
    }

    private fun badPath(path: String) = NfsException(
        "invalid NFS relative path: $path",
        text = text(TextId.NFS_BAD_PATH, path),
    )

    private fun badReply(detail: String) = NfsException(
        "bad NFS reply: $detail",
        text = text(TextId.NFS_BAD_REPLY, detail),
    )

    private fun displayPath(path: String): String {
        val clean = path.trim('/')
        return if (clean.isEmpty()) "/" else "/$clean"
    }

    private fun isUnsafeName(name: String): Boolean =
        name.indexOf('/') >= 0 || name.indexOf('\u0000') >= 0

    companion object {
        const val CONNECT_TIMEOUT_MS = 10_000
        const val IO_TIMEOUT_MS = 30_000
        const val DEFAULT_NFS_PORT = 2049
        const val MAX_XFER = 1024 * 1024
        const val DEFAULT_XFER = 64 * 1024
        private const val MAX_CACHED_HANDLES = 4096
        private const val MAX_DIR_ENTRIES = 200_000
        private const val MAX_FILENAME_BYTES = 1024
        private const val READDIR_MAXREPLY_HINT = 64 * 1024
        private const val READDIR_COUNT_HINT = 8 * 1024
        private const val CREATE_GUARDED = 1
        private const val STABLE_FILE_SYNC = 2
        private const val TIME_DONT_CHANGE = 0

        /**
         * 建立会话并挂载 [SmbServer.share] 指定的导出路径。
         *
         * @param portmapperPort 仅测试注入用；生产恒为 TCP/UDP 111
         */
        internal fun connect(
            server: SmbServer,
            connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
            ioTimeoutMs: Int = IO_TIMEOUT_MS,
            portmapperPort: Int = RpcConnection.PMAP_PORT,
        ): NfsClient {
            val host = server.host.trim()
            if (host.isEmpty()) {
                throw NfsException(
                    "NFS host is empty",
                    text = text(TextId.NFS_CONNECT_FAILED, host, server.port),
                )
            }
            val exportPath = NfsPaths.normalizeExport(server.share)
            if (exportPath.isEmpty()) {
                throw NfsException(
                    "NFS export path is empty",
                    text = text(TextId.NFS_EXPORT_REQUIRED),
                )
            }
            val mountPort = RpcConnection.portmapperGetPort(
                host, NfsConst.PROG_MOUNT, NfsConst.VERS_MOUNT, portmapperPort, connectTimeoutMs,
            )
            val mappedNfsPort = RpcConnection.portmapperGetPort(
                host, NfsConst.PROG_NFS, NfsConst.VERS_NFS, portmapperPort, connectTimeoutMs,
            )
            if (mountPort <= 0 || mappedNfsPort <= 0) {
                throw NfsException(
                    "rpcbind has no NFSv3 mapping on $host (mount=$mountPort nfs=$mappedNfsPort)",
                    text = text(TextId.NFS_PORTMAP_NO_NFS, "$host:${NfsConst.PROG_NFS}"),
                )
            }
            // 默认 2049 时以 rpcbind 登记的实际端口为准；用户显式改了端口则以用户为准
            val nfsPort = if (server.port == DEFAULT_NFS_PORT) mappedNfsPort else server.port
            val auth = buildAuthSys(server.nfsUid, server.nfsGid)

            var mountConn: RpcTransport? = null
            var nfsConn: RpcTransport? = null
            try {
                mountConn = RpcConnection.open(host, mountPort, connectTimeoutMs, ioTimeoutMs, "mountd")
                val rootFh = mountExport(mountConn, exportPath, auth)
                // L2：管线化只作用于 nfsd 长连接（READ/READDIR 热路径）；mountd 是短调用，
                // 保持串行。关掉开关时走原来的串行实现，行为与 2.3.1 完全一致。
                nfsConn = if (server.nfsPipelined) {
                    PipelinedRpcConnection.open(
                        host, nfsPort, connectTimeoutMs, ioTimeoutMs, "nfsd",
                    )
                } else {
                    RpcConnection.open(host, nfsPort, connectTimeoutMs, ioTimeoutMs, "nfsd")
                }
                val sizes = runCatching { queryFsinfo(nfsConn, rootFh, auth) }.getOrNull()
                val readMax = sizes?.first ?: DEFAULT_XFER
                val writeMax = sizes?.second ?: DEFAULT_XFER
                return NfsClient(
                    mountConn = mountConn,
                    nfsConn = nfsConn,
                    authSys = auth,
                    rootFh = rootFh,
                    readMax = readMax,
                    writeMax = writeMax,
                )
            } catch (e: Exception) {
                runCatching { nfsConn?.close() }
                runCatching { mountConn?.close() }
                throw e
            }
        }

        private fun mountExport(conn: RpcTransport, exportPath: String, auth: ByteArray): ByteArray {
            val w = XdrWriter(64 + exportPath.length).apply { string(exportPath) }
            val r = conn.call(
                NfsConst.PROG_MOUNT,
                NfsConst.VERS_MOUNT,
                NfsConst.MOUNT_MNT,
                auth,
                w.raw(),
                maxReplyBytes = 4096,
                opLabel = "MNT $exportPath",
            )
            val status = r.u32()
            if (status != 0) {
                throw NfsException(
                    "MNT $exportPath failed: status=$status (${mountStatusName(status)})",
                    text = text(TextId.NFS_MOUNT_FAILED, exportPath, mountStatusName(status)),
                )
            }
            val fh = r.opaque(128)
            if (fh.isEmpty()) {
                throw NfsException(
                    "MNT $exportPath returned empty handle",
                    text = text(TextId.NFS_MOUNT_FAILED, exportPath, "empty file handle"),
                )
            }
            return fh
        }

        private fun queryFsinfo(
            conn: RpcTransport,
            rootFh: ByteArray,
            auth: ByteArray,
        ): Pair<Int, Int>? {
            val w = XdrWriter(96).apply { opaque(rootFh) }
            val r = conn.call(
                NfsConst.PROG_NFS,
                NfsConst.VERS_NFS,
                NfsConst.PROC_FSINFO,
                auth,
                w.raw(),
                maxReplyBytes = 4096,
                opLabel = "FSINFO",
            )
            val status = r.u32()
            if (status != NfsConst.OK) return null
            // post_op_attr obj_attributes
            if (r.bool()) {
                r.skip(84) // fattr3 固定 84 字节
            }
            val rtMax = r.u32()
            val rtPref = r.u32()
            r.u32() // rtmult
            val wtMax = r.u32()
            val wtPref = r.u32()
            r.u32() // wtmult
            r.u32() // dtpref
            r.u64() // maxfilesize
            r.u32()
            r.u32() // time_delta
            r.u32() // properties
            val rChunk = chooseXfer(rtPref, rtMax)
            val wChunk = chooseXfer(wtPref, wtMax)
            return rChunk to wChunk
        }

        private fun chooseXfer(pref: Int, max: Int): Int {
            val v = if (pref > 0) pref else max
            if (v <= 0) return DEFAULT_XFER
            return v.coerceIn(1024, MAX_XFER)
        }

        private fun statusName(status: Int): String = when (status) {
            NfsConst.OK -> "OK"
            NfsConst.ERR_PERM -> "PERM"
            NfsConst.ERR_NOENT -> "NOENT"
            NfsConst.ERR_IO -> "IO"
            NfsConst.ERR_ACCES -> "ACCES"
            NfsConst.ERR_EXIST -> "EXIST"
            NfsConst.ERR_NOTDIR -> "NOTDIR"
            NfsConst.ERR_ISDIR -> "ISDIR"
            NfsConst.ERR_INVAL -> "INVAL"
            NfsConst.ERR_NOSPC -> "NOSPC"
            NfsConst.ERR_ROFS -> "ROFS"
            NfsConst.ERR_NAMETOOLONG -> "NAMETOOLONG"
            NfsConst.ERR_NOTEMPTY -> "NOTEMPTY"
            NfsConst.ERR_STALE -> "STALE"
            NfsConst.ERR_BADHANDLE -> "BADHANDLE"
            NfsConst.ERR_NOTSUPP -> "NOTSUPP"
            NfsConst.ERR_SERVERFAULT -> "SERVERFAULT"
            else -> "NFS3ERR_$status"
        }

        private fun mountStatusName(status: Int): String = when (status) {
            0 -> "OK"
            1 -> "PERM"
            2 -> "NOENT"
            5 -> "IO"
            13 -> "ACCES"
            20 -> "NOTDIR"
            22 -> "INVAL"
            63 -> "NAMETOOLONG"
            10004 -> "NOTSUPP"
            10006 -> "SERVERFAULT"
            else -> "MNT3ERR_$status"
        }
    }
}

/** NFS 文件属性（fattr3 的子集） */
internal data class FAttr(
    val type: Int,
    val mode: Int,
    val nlink: Int,
    val uid: Int,
    val gid: Int,
    val size: Long,
    val fileId: Long,
    val mtimeMs: Long,
    val ctimeMs: Long,
) {
    companion object {
        const val TYPE_REG = 1
        const val TYPE_DIR = 2
    }
}

/** 一个可随机读取的 NFS 文件。NFSv3 无服务端打开的句柄，关闭只是本地标记。 */
class NfsFile internal constructor(
    private val client: NfsClient,
    private val fh: ByteArray,
    val size: Long,
) : Closeable {

    @Volatile
    private var closed = false

    fun read(offset: Long, target: ByteArray, targetOffset: Int, length: Int): Int {
        if (closed) {
            throw NfsException("NFS file closed", text = text(TextId.NFS_CLOSED))
        }
        return client.readInto(fh, offset, target, targetOffset, length)
    }

    override fun close() {
        closed = true
    }
}
