package com.eleventv.tv.data.webdav

/**
 * 播放读取的预读缓冲（2.3.4，方案一：WebDAV 读取统计口径统一 + 补齐预读）。
 *
 * ## 为什么需要
 *
 * ExoPlayer 解封装每次只向 `DataSource.read()` 要几 KB（头、索引、帧片段），
 * 直接透传到网络流会导致「每次小读 = 一次底层读调用」：
 * - 统计上「本次已读 2.5 MB / 1124 次（均 2 KB/次）」看着像 1124 次网络小包读
 *   （实际只有 1 条 HTTP 流式响应），和 SMB/NFS 按 1MB 块读计数的口径完全对不上；
 * - 每次读都要穿过 OkHttp/Okio 的多层调用，读放大明显，且没有 SMB/NFS 那样的读前预取。
 *
 * 这里用与 SMB/NFS 相同的「预读块」思路：命中指纹/小请求从内存缓冲供给，缓冲耗尽时
 * 一次从底层流填充最多 [capBytes] 字节（可连续读多次源直到填满或 EOF），
 * 每次填充回调一次 [onFill]——调用方据此累加字节与「次」数，三协议口径一致。
 *
 * ## 语义
 * - 与 `InputStream.read` 一致：非 0 长度请求至少返回 1 字节（除非源已到末尾返回 -1）；
 * - 请求长度 ≥ [capBytes] 且缓冲未命中时直读进调用方缓冲，省一次拷贝；
 * - [reset] 丢弃缓冲并从新的绝对偏移重新开始（`open()` / seek 时调用）；
 * - 本类不依赖 Android，纯 JVM 单测直接覆盖填充、EOF、直读、reset 等全部路径。
 */
internal class PrefetchReader(
    private val capBytes: Int = DEFAULT_CAP_BYTES,
    /**
     * 底层顺序读：[source](dst, offset, length) 返回读到的字节数，-1 表示 EOF。
     * 允许返回少于 length 的字节（Okio/HTTP 流会这样），[fill] 会继续读直到填满或 EOF。
     */
    private val source: (ByteArray, Int, Int) -> Int,
    /** 每次实际从底层读满一块（或直读一块）后回调一次，参数为本次读到的字节数 */
    private val onFill: (Int) -> Unit = {},
) {

    init {
        require(capBytes > 0) { "capBytes must be positive" }
    }

    private var buffer = ByteArray(0)
    private var bufferStart = -1L
    private var bufferLen = 0
    private var position = 0L

    /** 重置到绝对偏移 [position] 并丢弃缓冲（`open()` 时调用） */
    fun reset(position: Long) {
        this.position = position
        bufferStart = -1L
        bufferLen = 0
    }

    fun position(): Long = position

    /**
     * 读最多 [length] 字节到 [target]；返回实际读取字节数，源已到末尾返回 -1。
     * [length] == 0 返回 0（与 InputStream / Media3 DataSource 约定一致）。
     */
    fun read(target: ByteArray, offset: Int, length: Int): Int {
        if (length <= 0) return 0
        serve(target, offset, length)?.let { return it }

        // 大块请求且缓冲未命中：直接读进调用方缓冲，不经过中间拷贝
        if (length >= capBytes) {
            var total = 0
            while (total < length) {
                val n = source(target, offset + total, length - total)
                if (n <= 0) break
                total += n
            }
            if (total <= 0) return -1
            position += total
            onFill(total)
            return total
        }

        val filled = fill()
        if (filled <= 0) return -1
        return serve(target, offset, length) ?: -1
    }

    /** 从底层一次填充一个预读块；返回填充字节数，EOF 返回 -1 */
    private fun fill(): Int {
        if (buffer.size < capBytes) buffer = ByteArray(capBytes)
        var filled = 0
        while (filled < capBytes) {
            val n = source(buffer, filled, capBytes - filled)
            if (n <= 0) break
            filled += n
        }
        if (filled <= 0) {
            bufferStart = -1L
            bufferLen = 0
            return -1
        }
        bufferStart = position
        bufferLen = filled
        onFill(filled)
        return filled
    }

    /** 命中缓冲区则拷贝并推进位置；未命中/已耗尽返回 null */
    private fun serve(target: ByteArray, offset: Int, length: Int): Int? {
        if (bufferLen <= 0) return null
        if (position < bufferStart || position >= bufferStart + bufferLen) return null
        val inBuffer = (position - bufferStart).toInt()
        val n = minOf(length, bufferLen - inBuffer)
        if (n <= 0) return null
        System.arraycopy(buffer, inBuffer, target, offset, n)
        position += n
        return n
    }

    companion object {
        /**
         * 单次预读块大小：256KB。
         *
         * 取 256KB 的权衡：起播填充延时可接受（11MB/s 下约 23ms），同时把 ExoPlayer
         * 的小读调用合并成百倍量级（2.5MB 文件约 10 次填充），统计口径与 SMB/NFS 一致。
         * 再大（1MB）在慢链路上会明显推迟首包返回。
         */
        const val DEFAULT_CAP_BYTES = 256 * 1024
    }
}
