package com.eleventv.tv.data.webdav

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.util.TreeMap

/**
 * WebDAV 播放的传输核心：用 OkHttp 发 GET、处理 Range / 偏移跳过 / 416 末尾语义 / 长度计算。
 *
 * 单独从 [WebDavDataSource] 拆出来，是为了让这部分逻辑能在 JVM 单测里直接用假
 * OkHttpClient 跑全流程（Media3 的 `DataSpec` / `android.net.Uri` 在纯 JVM 单测里不可用）。
 * 本类不依赖任何 Android 类型。
 */
internal class WebDavHttpReader(
    private val client: OkHttpClient,
    /** 默认请求头（如 Authorization），优先级最低 */
    private val defaultRequestProperties: Map<String, String>,
    private val userAgent: String,
) {

    /** 非 2xx 响应（或跳过偏移失败）；由 [WebDavDataSource] 映射成 Media3 的异常类型 */
    class StatusException(
        val code: Int,
        val statusMessage: String?,
        val headers: Map<String, List<String>>,
        val errorBody: ByteArray,
        /** 是否属于「读取位置超出文件范围」（416 或跳过失败） */
        val positionOutOfRange: Boolean,
    ) : IOException("HTTP $code")

    private val lock = Any()

    @Volatile private var call: Call? = null
    @Volatile private var responseBody: ResponseBody? = null
    @Volatile private var inputStream: InputStream? = null
    private var bytesRemaining: Long = UNBOUNDED

    @Volatile var responseCode: Int = -1
        private set
    @Volatile var responseHeaders: Map<String, List<String>> = emptyMap()
        private set
    @Volatile var finalUrl: String = ""
        private set

    /**
     * 发起请求并准备读取。返回可读字节数（[UNBOUNDED] = 直到流结束）。
     * 416 且请求位置正好等于文件长度时返回 0（Media3 的「位置在末尾」约定）。
     */
    fun open(
        url: String,
        position: Long,
        length: Long,
        requestHeaders: Map<String, String>,
        errorBodyMax: Long = ERROR_BODY_MAX,
    ): Long {
        close()
        val headers = HashMap<String, String>()
        headers.putAll(defaultRequestProperties)
        headers.putAll(requestHeaders)
        val builder = Request.Builder().url(url)
        headers.forEach { (name, value) -> builder.header(name, value) }
        buildRangeRequestHeader(position, length)?.let { builder.header("Range", it) }
        if (userAgent.isNotEmpty()) builder.header("User-Agent", userAgent)
        // 与 Media3 DefaultHttpDataSource 一致：不协商 gzip，保证 Range 偏移与长度语义正确
        builder.header("Accept-Encoding", "identity")

        val newCall = client.newCall(builder.get().build())
        synchronized(lock) { call = newCall }
        val response = try {
            newCall.execute()
        } catch (e: IOException) {
            synchronized(lock) { if (call === newCall) call = null }
            throw e
        }

        val code = response.code
        val message = response.message
        responseCode = code
        finalUrl = response.request.url.toString()
        val headersMap: Map<String, List<String>> =
            TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER).also { m ->
                response.headers.names().forEach { name -> m[name] = response.headers.values(name) }
            }
        responseHeaders = headersMap

        if (code !in 200..299) {
            if (code == 416) {
                val documentSize = parseDocumentSize(response.header("Content-Range"))
                if (position == documentSize) {
                    response.close()
                    synchronized(lock) { if (call === newCall) call = null }
                    bytesRemaining = if (length != UNBOUNDED) length else 0L
                    return bytesRemaining
                }
            }
            val errorBody = runCatching { response.peekBody(errorBodyMax).bytes() }
                .getOrDefault(ByteArray(0))
            response.close()
            synchronized(lock) { if (call === newCall) call = null }
            responseCode = -1
            throw StatusException(
                code = code,
                statusMessage = message,
                headers = headersMap,
                errorBody = errorBody,
                positionOutOfRange = code == 416,
            )
        }

        val body = response.body
        if (body == null) {
            response.close()
            synchronized(lock) { if (call === newCall) call = null }
            responseCode = -1
            throw IOException("Empty response body")
        }

        // 服务器不支持 Range、返回 200 时，需要手动跳过请求位置之前的字节
        val bytesToSkip = if (code == 200 && position != 0L) position else 0L
        val buffered = body.source()
        if (bytesToSkip > 0) {
            try {
                buffered.skip(bytesToSkip)
            } catch (e: EOFException) {
                runCatching { body.close() }
                synchronized(lock) { if (call === newCall) call = null }
                responseCode = -1
                throw StatusException(
                    code = code,
                    statusMessage = message,
                    headers = headersMap,
                    errorBody = ByteArray(0),
                    positionOutOfRange = true,
                )
            } catch (e: IOException) {
                runCatching { body.close() }
                synchronized(lock) { if (call === newCall) call = null }
                responseCode = -1
                throw e
            }
        }

        val contentLength = parseContentLength(
            response.header("Content-Length"),
            response.header("Content-Range"),
        )
        val remaining = when {
            length != UNBOUNDED -> length
            contentLength != UNBOUNDED -> (contentLength - bytesToSkip).coerceAtLeast(0)
            else -> UNBOUNDED
        }
        responseBody = body
        inputStream = buffered.inputStream()
        bytesRemaining = remaining
        return remaining
    }

    /** 读一段数据；返回 -1 表示流结束（与 Media3 `C.RESULT_END_OF_INPUT` 一致） */
    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return -1
        val toRead = if (bytesRemaining == UNBOUNDED) {
            length
        } else {
            minOf(length.toLong(), bytesRemaining).toInt()
        }
        if (toRead == 0) return -1
        val stream = inputStream ?: return -1
        val read = stream.read(buffer, offset, toRead)
        if (read == -1) return -1
        if (bytesRemaining != UNBOUNDED) bytesRemaining -= read
        return read
    }

    fun close() {
        val stream: InputStream?
        val body: ResponseBody?
        val c: Call?
        synchronized(lock) {
            stream = inputStream
            body = responseBody
            c = call
            inputStream = null
            responseBody = null
            call = null
            bytesRemaining = 0L
            responseCode = -1
            responseHeaders = emptyMap()
        }
        // 先取消底层 Call 再关流：取消会打断阻塞中的 read，关流释放缓冲
        runCatching { c?.cancel() }
        runCatching { stream?.close() }
        runCatching { body?.close() }
    }

    companion object {
        const val UNBOUNDED = -1L
        private const val ERROR_BODY_MAX = 64L * 1024
        private val CONTENT_RANGE_WITH_START_AND_END = Regex("""bytes (\d+)-(\d+)/(?:\d+|\*)""")
        private val CONTENT_RANGE_WITH_SIZE = Regex("""bytes (?:(?:\d+-\d+)|(?:\*))/(\d+)""")

        /** 与 Media3 `HttpUtil.buildRangeRequestHeader` 等价（不依赖 Android 的 TextUtils） */
        fun buildRangeRequestHeader(position: Long, length: Long): String? {
            if (position == 0L && length == UNBOUNDED) return null
            return if (length == UNBOUNDED) {
                "bytes=$position-"
            } else {
                "bytes=$position-${position + length - 1}"
            }
        }

        /** 从 `Content-Range` 解析文件总长度（`bytes 5-8/10` 或 `bytes * /10`），解析不了返回 -1 */
        fun parseDocumentSize(contentRangeHeader: String?): Long {
            if (contentRangeHeader.isNullOrEmpty()) return UNBOUNDED
            val m = CONTENT_RANGE_WITH_SIZE.matchEntire(contentRangeHeader) ?: return UNBOUNDED
            return m.groupValues[1].toLongOrNull() ?: UNBOUNDED
        }

        /**
         * 从 Content-Length / Content-Range 确定响应体长度；两者不一致取较大值
         * （与 Media3 `HttpUtil.getContentLength` 的防御策略一致）。
         */
        fun parseContentLength(contentLengthHeader: String?, contentRangeHeader: String?): Long {
            var contentLength = contentLengthHeader?.toLongOrNull() ?: UNBOUNDED
            if (!contentRangeHeader.isNullOrEmpty()) {
                val m = CONTENT_RANGE_WITH_START_AND_END.matchEntire(contentRangeHeader)
                if (m != null) {
                    val start = m.groupValues[1].toLongOrNull()
                    val end = m.groupValues[2].toLongOrNull()
                    if (start != null && end != null) {
                        val fromRange = end - start + 1
                        contentLength = if (contentLength < 0) fromRange else maxOf(contentLength, fromRange)
                    }
                }
            }
            return contentLength
        }
    }
}
