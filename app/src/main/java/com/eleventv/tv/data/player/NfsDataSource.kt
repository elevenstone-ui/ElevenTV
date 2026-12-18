package com.eleventv.tv.data.player

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import com.eleventv.tv.R
import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.data.model.TextId
import com.eleventv.tv.data.model.text
import com.eleventv.tv.data.nfs.NfsClient
import com.eleventv.tv.data.nfs.NfsException
import com.eleventv.tv.data.nfs.NfsFile

/**
 * NFS 播放统计。字段口径与 [SmbIoStats]/[HttpIoStats] 对齐，供播放页的缓冲提示、
 * 12 秒「零字节读取」判定共用一套逻辑。
 */
object NfsIoStats {

    @Volatile
    var active = false

    @Volatile
    var bytesRead: Long = 0

    @Volatile
    var lastError: String? = null

    private var readCalls = 0
    private var openCalls = 0
    private var openCostMs = 0L
    private var reconnects = 0
    private var firstReadCostMs = -1L
    private var startedAtMs = SystemClock.elapsedRealtime()

    @Synchronized
    fun reset(active: Boolean) {
        this.active = active
        bytesRead = 0
        lastError = null
        readCalls = 0
        openCalls = 0
        openCostMs = 0L
        reconnects = 0
        firstReadCostMs = -1L
        startedAtMs = SystemClock.elapsedRealtime()
    }

    @Synchronized
    fun addRead(n: Int) {
        bytesRead += n
        readCalls++
    }

    @Synchronized
    fun incOpen() {
        openCalls++
    }

    @Synchronized
    fun addOpenCost(ms: Long) {
        openCostMs += ms
    }

    @Synchronized
    fun incReconnect() {
        reconnects++
    }

    @Synchronized
    fun noteFirstRead(ms: Long) {
        if (firstReadCostMs < 0) firstReadCostMs = ms
    }

    @Synchronized
    fun summary(res: android.content.res.Resources): String = when {
        !active -> ""
        bytesRead <= 0 -> {
            val errTail = lastError?.let { res.getString(R.string.player_io_last_error_fmt, it.take(60)) } ?: ""
            res.getString(R.string.player_io_zero_smb_fmt, openCalls, openCostMs, errTail)
        }
        else -> {
            val avgKb = if (readCalls > 0) bytesRead / 1024 / readCalls.toLong() else 0L
            val re = if (reconnects > 0) res.getString(R.string.player_io_reconnect_fmt, reconnects) else ""
            res.getString(
                R.string.player_io_read_fmt,
                bytesRead / 1024.0 / 1024.0,
                readCalls,
                avgKb,
                if (firstReadCostMs < 0) 0L else firstReadCostMs,
                re,
            )
        }
    }
}

/**
 * 让 ExoPlayer 从 NFSv3 导出读取视频。
 *
 * 与 [SmbDataSource] 同一套策略：预读 1MB（NFS 每次 READ 都是一个 RPC 往返，小块直读会被
 * 往返延迟拖死）、连接断了原地重连并接着原偏移读、close 后重连回来的句柄要丢弃。
 * 底层 [NfsClient] 每个实例一条 TCP 会话；断线时整条重连并重新 MNT。
 */
@UnstableApi
class NfsDataSource(
    private val server: SmbServer,
) : BaseDataSource(/* isNetwork = */ true) {

    private var client: NfsClient? = null
    private var file: NfsFile? = null
    private var openedUri: Uri? = null

    private var path: String = ""
    private var readPosition = 0L
    private var bytesRemaining = C.LENGTH_UNSET.toLong()
    private var transferring = false

    @Volatile
    private var closed = false

    private var prefetch = ByteArray(0)
    private var prefetchStart = -1L
    private var prefetchLength = 0
    private var prefetchCap = PrefetchPolicy.BLOCK_BYTES
    private var shortStreak = 0

    override fun open(dataSpec: DataSpec): Long {
        val beginAt = System.nanoTime()

        val target = dataSpec.uri.path?.trimStart('/').orEmpty()
        if (target.isBlank()) {
            throw DataSourceException(
                NfsException(
                    "NFS URI has no path: ${dataSpec.uri}",
                    text = text(TextId.NFS_BAD_PATH, dataSpec.uri.toString()),
                ),
                PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            )
        }

        path = target
        openedUri = dataSpec.uri
        closed = false
        val f = openHandle(target)
        if (closed) {
            // openHandle 期间被并发 close()：这条连接/句柄已无人持有，必须自己收掉
            runCatching { f.close() }
            closeClient()
            throw DataSourceException(
                NfsException("closed", text = text(TextId.NFS_CLOSED)),
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            )
        }
        file = f

        val length = f.size
        val start = when {
            length < 0 -> dataSpec.position
            dataSpec.position > length -> length
            else -> dataSpec.position
        }
        readPosition = start
        bytesRemaining = if (length < 0) Long.MAX_VALUE else length - start
        prefetchStart = -1L
        prefetchLength = 0
        prefetchCap = PrefetchPolicy.BLOCK_BYTES
        shortStreak = 0

        NfsIoStats.addOpenCost((System.nanoTime() - beginAt) / 1_000_000)

        transferStarted(dataSpec)
        transferring = true
        return if (length < 0) C.LENGTH_UNSET.toLong() else bytesRemaining
    }

    private fun openHandle(target: String): NfsFile {
        var last: Exception? = null
        for (attempt in 0 until OPEN_ATTEMPTS) {
            NfsIoStats.incOpen()
            try {
                val c = client ?: NfsClient.connect(server).also { client = it }
                return c.openFile(target)
            } catch (e: NfsException) {
                if (e.notFound) {
                    NfsIoStats.lastError = e.message
                    throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
                }
                last = e
            } catch (e: Exception) {
                last = e
            }
            NfsIoStats.lastError = last?.message ?: last?.javaClass?.simpleName
            Log.w(TAG, "打开 NFS ${server.display}/$target 失败，重连后重试（第 ${attempt + 1} 次）：${last?.message}")
            closeClient()
        }
        throw DataSourceException(
            last ?: NfsException(
                "open failed: $target",
                text = text(TextId.NFS_CONNECT_FAILED, server.host, server.port),
            ),
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        )
    }

    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        if (file == null) return C.RESULT_END_OF_INPUT

        val toRead = if (bytesRemaining == Long.MAX_VALUE) {
            length
        } else {
            minOf(length.toLong(), bytesRemaining).toInt()
        }
        if (toRead <= 0) return eof()

        serveFromPrefetch(target, offset, toRead)?.let { return it }

        var attempt = 0
        var zeroReadStreak = 0
        while (true) {
            val f = file ?: return C.RESULT_END_OF_INPUT
            var reason: String
            try {
                val n = readFromServer(f, target, offset, toRead)
                if (n > 0) return n
                zeroReadStreak++
                if (bytesRemaining == Long.MAX_VALUE) {
                    if (zeroReadStreak >= 2) return eof()
                } else if (attempt >= RECOVER_ATTEMPTS) {
                    closeClient()
                    throw DataSourceException(
                        NfsException(
                            "zero reads: ${attempt + 1}, $bytesRemaining bytes left",
                            text = text(TextId.NFS_IO_FAILED, "READ", "zero bytes"),
                        ),
                        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    )
                }
                reason = "读到 0 字节"
            } catch (e: Exception) {
                NfsIoStats.lastError = e.message ?: e.javaClass.simpleName
                if (e is NfsException && e.notFound) {
                    throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
                }
                if (attempt >= RECOVER_ATTEMPTS) {
                    Log.w(TAG, "NFS 读取在 $readPosition 处彻底失败（重连 $attempt 次）", e)
                    throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
                }
                reason = e.message ?: e.javaClass.simpleName
            }
            attempt++
            try {
                reattach(reason)
            } catch (re: Exception) {
                throw DataSourceException(re, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
            }
        }
    }

    private fun serveFromPrefetch(target: ByteArray, offset: Int, toRead: Int): Int? {
        if (readPosition < prefetchStart) return null
        if (readPosition >= prefetchStart + prefetchLength) return null
        val inBuffer = (readPosition - prefetchStart).toInt()
        val n = minOf(toRead, prefetchLength - inBuffer)
        if (n <= 0) return null
        System.arraycopy(prefetch, inBuffer, target, offset, n)
        advance(n)
        return n
    }

    private fun readFromServer(f: NfsFile, target: ByteArray, offset: Int, toRead: Int): Int {
        if (toRead >= prefetchCap) {
            val beginAt = System.nanoTime()
            val n = f.read(readPosition, target, offset, toRead)
            if (n > 0) {
                NfsIoStats.addRead(n)
                NfsIoStats.noteFirstRead((System.nanoTime() - beginAt) / 1_000_000)
                advance(n)
            }
            return n
        }

        if (prefetch.size < prefetchCap) prefetch = ByteArray(prefetchCap)
        val want = if (bytesRemaining == Long.MAX_VALUE) {
            prefetchCap
        } else {
            minOf(prefetchCap.toLong(), bytesRemaining).toInt()
        }
        val beginAt = System.nanoTime()
        val filled = f.read(readPosition, prefetch, 0, want)
        if (filled <= 0) return filled
        NfsIoStats.addRead(filled)
        prefetchStart = readPosition
        prefetchLength = filled

        PrefetchPolicy.evaluate(
            current = prefetchCap,
            want = want,
            filled = filled,
            remaining = bytesRemaining,
            streak = shortStreak,
        ).let {
            prefetchCap = it.capBytes
            shortStreak = it.shortStreak
        }

        val n = minOf(toRead, filled)
        System.arraycopy(prefetch, 0, target, offset, n)
        advance(n)
        NfsIoStats.noteFirstRead((System.nanoTime() - beginAt) / 1_000_000)
        return n
    }

    private fun reattach(reason: String) {
        Log.w(TAG, "NFS 读取中断（$reason），在 $readPosition 处重连")
        runCatching { file?.close() }
        file = null
        prefetchStart = -1L
        prefetchLength = 0
        closeClient()
        val fresh = openHandle(path)
        if (closed) {
            // openHandle 已经建立了新 NfsClient（挂在 client 上），只关文件句柄会漏掉整条 TCP 会话
            runCatching { fresh.close() }
            closeClient()
            throw NfsException("closed", text = text(TextId.NFS_CLOSED))
        }
        file = fresh
        NfsIoStats.incReconnect()
    }

    private fun closeClient() {
        runCatching { client?.close() }
        client = null
    }

    private fun eof(): Int {
        bytesRemaining = 0
        return C.RESULT_END_OF_INPUT
    }

    private fun advance(n: Int) {
        readPosition += n
        if (bytesRemaining != Long.MAX_VALUE) bytesRemaining -= n
        bytesTransferred(n)
    }

    override fun getUri(): Uri? = openedUri

    override fun close() {
        closed = true
        try {
            runCatching { file?.close() }
        } finally {
            file = null
            closeClient()
            openedUri = null
            path = ""
            readPosition = 0L
            bytesRemaining = C.LENGTH_UNSET.toLong()
            prefetchStart = -1L
            prefetchLength = 0
            if (transferring) {
                transferring = false
                runCatching { transferEnded() }
            }
        }
    }

    @UnstableApi
    class Factory(
        private val server: SmbServer,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = NfsDataSource(server)
    }

    private companion object {
        const val TAG = "ElevenTV"
        const val OPEN_ATTEMPTS = 2
        const val RECOVER_ATTEMPTS = 2
    }
}
