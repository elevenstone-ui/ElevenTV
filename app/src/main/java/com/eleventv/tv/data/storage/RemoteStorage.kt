package com.eleventv.tv.data.storage

import java.io.Closeable
import java.io.IOException

/** 目录项：SMB 与 WebDAV 能给出的公共字段 */
data class RemoteEntry(
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val modifiedAt: Long,
    /** 创建时间：代表「这个文件什么时候进的库」，比 mtime 更接近「最近添加」 */
    val createdAt: Long = 0L,
)

/**
 * 远程目录访问。
 *
 * 扫描、NFO 导入与 NFO 导出共用这一层：列目录、读小文件（NFO）、写小文件（NFO）。
 * 视频取流不走这里——SMB 用 `SmbDataSource`，WebDAV 直接交给 Media3 的 `HttpDataSource`。
 * 把播放链路塞进同一个接口只会让它多一层没必要的抽象。
 */
interface RemoteStorage : Closeable {

    /** 日志用：`smb://nas/media` / `http://nas:5005` */
    val label: String

    /**
     * 列出目录。
     *
     * @param path 共享/服务根下的相对路径，空串表示根
     * @throws IOException 目录不存在、权限不足、连接失败
     */
    fun list(path: String): List<RemoteEntry>

    /**
     * 读取整个文件（用于 NFO 这类小文本）。
     *
     * @throws IOException 文件不存在、读取失败、或体积超过 [maxBytes]
     */
    fun read(path: String, maxBytes: Int = DEFAULT_READ_MAX_BYTES): ByteArray

    /**
     * 写入文件，覆盖已有内容（用于 NFO 导出）。
     *
     * @throws IOException 目录不存在、没有写权限或写入失败
     */
    fun write(path: String, bytes: ByteArray)

    companion object {
        /** 读取小文件的上限：NFO 正常只有几 KB，2MB 足够且防止异常大文件拖垮扫描 */
        const val DEFAULT_READ_MAX_BYTES = 2 * 1024 * 1024
    }
}
