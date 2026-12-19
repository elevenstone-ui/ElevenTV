package com.eleventv.tv.data.webdav

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import okhttp3.OkHttpClient

/**
 * WebDAV 播放用的 HTTP 数据源：基于 OkHttp，**按服务器自己的证书 pin** 建立 TLS 连接。
 *
 * ## 为什么不用 Media3 的 DefaultHttpDataSource（审查 2.2.27 P2）
 *
 * `DefaultHttpDataSource` 走 `HttpsURLConnection`，而后者没有公开入口给单次请求注入
 * 自定义 `SSLSocketFactory`；之前只能修改进程级 `HttpsURLConnection` 默认值，把所有
 * NAS 的证书指纹合并成一个全局信任集合——既扩大跨主机信任范围，又影响所有其它走
 * `HttpsURLConnection` 的代码路径。
 *
 * 这里用项目已有的 OkHttp（[DavHttp.playbackClient]）按当前服务器的 `tlsFingerprint`
 * 创建客户端，TLS 信任范围严格限定在这一台服务器/这一张证书；不再触碰任何进程级默认值。
 *
 * ## 行为对齐 DefaultHttpDataSource
 *
 * 传输细节（Range、200 偏移跳过、416 末尾、长度解析）在 [WebDavHttpReader] 里，
 * 由 JVM 单测直接覆盖；本类只负责 Media3 `DataSource` 契约与异常映射：
 * - 支持 Range（`DataSpec.position` / `length`）；
 * - 416 且请求位置正好等于文件长度时按「读取位置在末尾」正常返回；
 * - 非 2xx 抛 [HttpDataSource.InvalidResponseCodeException]（保留响应码与响应体）；
 * - 显式 `Accept-Encoding: identity`，不透明解压，保证偏移与长度语义正确；
 * - 跟随同协议重定向（OkHttp `followRedirects=true`、`followSslRedirects=false`）；
 * - 只支持播放链路用到的 GET。
 *
 * ## 预读缓冲与读取统计（2.3.4 / 方案一）
 *
 * ExoPlayer 解封装每次只要几 KB，直接透传会让「已读 X MB / N 次（均 2KB/次）」里的
 * 「次」变成 DataSource.read() 调用次数，既误导排查又与 SMB/NFS 的块读口径不一致。
 * 现在经 [PrefetchReader] 按 256KB 预读块供给：小块命中内存缓冲，缓冲耗尽时一次向
 * 网络填充一块并调一次 `bytesTransferred(filled)`——统计里的「次」与 SMB/NFS 一样
 * 表示「实际向存储读块的次数」，均摊值回到块大小量级；同时补上了 WebDAV 之前没有的
 * 读前预取。
 */
@UnstableApi
class WebDavDataSource internal constructor(
    client: OkHttpClient,
    defaultRequestProperties: Map<String, String>,
    userAgent: String,
) : BaseDataSource(/* isNetwork= */ true), HttpDataSource {

    private val requestProperties = HttpDataSource.RequestProperties()
    private val reader = WebDavHttpReader(client, defaultRequestProperties, userAgent)

    /**
     * 预读缓冲：小块请求命中内存缓冲，缓冲耗尽时一次向网络填充一块。
     * 每次填充通过 `bytesTransferred(filled)` 上报一次——TransferListener（HttpIoStats）
     * 因此按「块读次数」计数，与 SMB/NFS 口径一致（2.3.4 / 方案一）。
     */
    private val prefetch = PrefetchReader(
        source = { dst, off, len -> reader.read(dst, off, len) },
        onFill = { filled -> bytesTransferred(filled) },
    )

    private var currentSpec: DataSpec? = null
    private var currentUri: Uri? = null
    @Volatile private var currentResponseCode: Int = -1
    @Volatile private var currentResponseHeaders: Map<String, List<String>> = emptyMap()
    private var transferStartedFlag = false

    override fun setRequestProperty(name: String, value: String) {
        requestProperties.set(name, value)
    }

    override fun clearRequestProperty(name: String) {
        requestProperties.remove(name)
    }

    override fun clearAllRequestProperties() {
        requestProperties.clear()
    }

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        currentSpec = dataSpec
        if (dataSpec.httpBody != null || dataSpec.httpMethod != DataSpec.HTTP_METHOD_GET) {
            throw HttpDataSource.HttpDataSourceException(
                "WebDAV playback only supports GET",
                dataSpec,
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN,
            )
        }

        val headers = HashMap<String, String>()
        headers.putAll(requestProperties.snapshot)
        headers.putAll(dataSpec.httpRequestHeaders)

        val remaining = try {
            reader.open(
                url = dataSpec.uri.toString(),
                position = dataSpec.position,
                length = dataSpec.length,
                requestHeaders = headers,
            )
        } catch (e: WebDavHttpReader.StatusException) {
            if (e.positionOutOfRange && e.code in 200..299) {
                // 服务器忽略了 Range，且请求位置超出文件末尾
                throw HttpDataSource.HttpDataSourceException(
                    DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE),
                    dataSpec,
                    PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                    HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                )
            }
            val cause = if (e.positionOutOfRange) {
                DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            } else {
                null
            }
            throw HttpDataSource.InvalidResponseCodeException(
                e.code,
                e.statusMessage,
                cause,
                e.headers,
                dataSpec,
                e.errorBody,
            )
        } catch (e: java.io.IOException) {
            throw HttpDataSource.HttpDataSourceException.createForIOException(
                e, dataSpec, HttpDataSource.HttpDataSourceException.TYPE_OPEN,
            )
        }

        currentUri = Uri.parse(reader.finalUrl.ifEmpty { dataSpec.uri.toString() })
        currentResponseHeaders = reader.responseHeaders
        currentResponseCode = reader.responseCode
        // 预读缓冲从 DataSpec.position 起算（200 忽略 Range 时 reader 已跳过偏移，实际起点仍是 position）
        prefetch.reset(dataSpec.position)
        transferStarted(dataSpec)
        transferStartedFlag = true
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val read = try {
            prefetch.read(buffer, offset, length)
        } catch (e: java.io.IOException) {
            val spec = currentSpec ?: throw e
            throw HttpDataSource.HttpDataSourceException.createForIOException(
                e, spec, HttpDataSource.HttpDataSourceException.TYPE_READ,
            )
        }
        if (read == -1) return C.RESULT_END_OF_INPUT
        return read
    }

    override fun getUri(): Uri? = currentUri

    override fun getResponseCode(): Int = currentResponseCode

    override fun getResponseHeaders(): Map<String, List<String>> = currentResponseHeaders

    override fun close() {
        val needEnd = transferStartedFlag
        transferStartedFlag = false
        prefetch.reset(0L)
        reader.close()
        currentUri = null
        currentResponseHeaders = emptyMap()
        currentResponseCode = -1
        currentSpec = null
        if (needEnd) transferEnded()
    }

    /** 播放用的数据源工厂：按服务器 pin 创建 OkHttp 客户端，并保留 Media3 的配置入口 */
    class Factory(
        private val tlsFingerprint: String? = null,
    ) : HttpDataSource.Factory {

        private val defaultRequestProperties = HttpDataSource.RequestProperties()
        private var userAgent: String = WebDavDataSource.DEFAULT_USER_AGENT
        private var connectTimeoutMs: Int = WebDavDataSource.DEFAULT_CONNECT_TIMEOUT_MS
        private var readTimeoutMs: Int = WebDavDataSource.DEFAULT_READ_TIMEOUT_MS
        private var transferListener: TransferListener? = null

        override fun setDefaultRequestProperties(
            defaultRequestProperties: Map<String, String>,
        ): Factory = apply {
            this.defaultRequestProperties.clearAndSet(defaultRequestProperties)
        }

        fun setUserAgent(userAgent: String?): Factory = apply {
            this.userAgent = userAgent ?: WebDavDataSource.DEFAULT_USER_AGENT
        }

        fun setConnectTimeoutMs(timeoutMs: Int): Factory = apply { connectTimeoutMs = timeoutMs }

        fun setReadTimeoutMs(timeoutMs: Int): Factory = apply { readTimeoutMs = timeoutMs }

        fun setTransferListener(listener: TransferListener?): Factory = apply {
            transferListener = listener
        }

        override fun createDataSource(): HttpDataSource {
            val client = DavHttp.playbackClient(tlsFingerprint, connectTimeoutMs, readTimeoutMs)
            return WebDavDataSource(client, defaultRequestProperties.snapshot, userAgent).also { dataSource ->
                transferListener?.let { dataSource.addTransferListener(it) }
            }
        }
    }

    private companion object {
        const val DEFAULT_USER_AGENT = "ElevenTV/2.0"
        const val DEFAULT_CONNECT_TIMEOUT_MS = 15_000
        const val DEFAULT_READ_TIMEOUT_MS = 30_000
    }
}
