package com.eleventv.tv.data.nfs

import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.data.storage.RemoteEntry
import com.eleventv.tv.data.storage.RemoteStorage

/**
 * 把 NFSv3 会话适配成通用 [RemoteStorage]（扫描、NFO 导入/导出共用）。
 *
 * 每次 `use` 建立一条独立会话并在结束时直接关连接（2.3.5 起不再发 UMNT——NFSv3 无状态、
 * 服务端超时自清，半死连接下等应答会阻塞 30s）；不需要像 SMB 那样维护长连接池。
 * 播放走 [NfsDataSource]，自己管理重连。
 */
class NfsStorage(private val server: SmbServer) : RemoteStorage {

    private val client = NfsClient.connect(server)

    override val label: String
        get() = server.nfsUrl

    override fun list(path: String): List<RemoteEntry> = client.list(path)

    override fun read(path: String, maxBytes: Int): ByteArray = client.readSmall(path, maxBytes)

    override fun write(path: String, bytes: ByteArray) = client.writeFile(path, bytes)

    /** 随机读取句柄（测速用） */
    fun open(path: String): NfsFile = client.openFile(path)

    override fun close() = client.close()
}
