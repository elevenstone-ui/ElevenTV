package com.eleventv.tv.data.scrape

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 刮削完成后把本地 `library.db` 推给图片反代（NAS），触发缓存预热。
 *
 * 背景：NAS 侧的 `prewarm.py` 读的是它自己那份 `library.db` 副本，以前只能手动从电视
 * 推过去。App 刮完新片后如果不推，新海报要等用户点开才下载（首屏慢）。这里把「推库」
 * 变成刮削收尾的自动动作——App 主动 POST 一份一致快照到反代的 `/__sync` 端点，NAS
 * 落盘后自己拉起 prewarm，全程无人值守。
 *
 * 设计约束：
 * - 只在用户配置了自建反代前缀（[imageBaseUrl] / `fanartImageBaseUrl`）时启用；官方直连 /
 *   空配置不推。自建 NAS 反代前缀（如 `http://192.168.50.79:18080/t/p`）照常推导 `/__sync`；
 *   已知公共图片网关（`wsrv.nl` / `images.weserv.nl` 等）只提供图片转存、没有 `/__sync`
 *   端点，也不应收到整份媒体库快照，[endpointFrom] 对其返回 null（2.4.10 审查 P1-1 澄清）。
 * - 纯函数 [endpointFrom] 负责从前缀推断 origin，便于 JVM 单测。
 * - 上传失败只是记日志，绝不抛给刮削流程（刮削结果 already saved）。
 */
object ImageCacheSync {

    const val SYNC_PATH = "/__sync"

    private val OCTET_STREAM = "application/octet-stream".toMediaType()

    /** 官方 CDN 直连时没有反代端可推，跳过。 */
    private val OFFICIAL_HOSTS = setOf("image.tmdb.org", "assets.fanart.tv")

    /**
     * 已知公共图片网关（只做图片转存/代理，没有 `/__sync` 端点）：
     * 即使设置里填了它们，也不向其 POST 整份 `library.db`。
     * 自建 NAS 反代（内网 IP / 自定义域名）不受影响，保持原推库行为。
     */
    private val PUBLIC_IMAGE_GATEWAYS = setOf(
        "wsrv.nl",
        "images.weserv.nl",
    )

    private fun isPublicImageGateway(host: String): Boolean {
        val h = host.lowercase()
        return PUBLIC_IMAGE_GATEWAYS.any { h == it || h.endsWith(".$it") }
    }

    /**
     * 从图片反代前缀推断同步端点。纯函数，无副作用，可单测。
     *
     * 例：`http://192.168.50.79:18080/t/p` → `http://192.168.50.79:18080/__sync`
     *
     * @return 完整的同步 URL；空串 / 非法 URL / 官方域名 / 公共图片网关 / 非 http(s) 返回 null。
     */
    fun endpointFrom(imageBaseUrl: String): String? {
        val raw = imageBaseUrl.trim()
        if (raw.isEmpty()) return null
        val url = raw.toHttpUrlOrNull() ?: return null
        if (url.scheme != "http" && url.scheme != "https") return null
        val host = url.host
        if (OFFICIAL_HOSTS.any { host.equals(it, ignoreCase = true) }) return null
        if (isPublicImageGateway(host)) return null
        return url.scheme + "://" + host + ":" + url.port + SYNC_PATH
    }

    /**
     * 上传 db 快照到反代。可取消挂起函数：用 `enqueue` 而非阻塞 `execute()`，
     * 协程取消时立刻 `call.cancel()` 断开 socket（与 [Http] 的其它请求一致）。
     *
     * @param client 可注入以便单测用本地 HttpServer；生产走共享客户端。
     * @param token 可选同步令牌（NAS 的 `sync_token.txt`）；非空时带 `X-Sync-Token` 头。
     * @return 成功 true；任何异常、4xx/5xx 或取消都返回 false（调用方只记日志）。
     */
    suspend fun upload(
        endpoint: String,
        db: File,
        client: OkHttpClient = Http.client,
        token: String = "",
    ): Boolean {
        if (!db.isFile) return false
        return try {
            val body = db.asRequestBody(OCTET_STREAM)
            val builder = Request.Builder().url(endpoint).post(body)
            val tok = token.trim()
            if (tok.isNotEmpty()) builder.header("X-Sync-Token", tok)
            val request = builder.build()
            executeCancellable(request, client).use { it.isSuccessful }
        } catch (e: CancellationException) {
            false
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 快照文件内容 md5（流式 64KB 缓冲），用于「内容没变就不重复上传」判断。
     * 失败（文件缺失/读异常）返回 null，调用方退化为照常上传。
     */
    fun digestOf(db: File): String? = try {
        val md = MessageDigest.getInstance("MD5")
        db.inputStream().use { ins ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        md.digest().joinToString("") { "%02x".format(it) }
    } catch (e: Exception) {
        null
    }

    private suspend fun executeCancellable(
        request: Request,
        client: OkHttpClient,
    ): Response = suspendCancellableCoroutine { cont ->
        val call: Call = client.newCall(request)
        cont.invokeOnCancellation { runCatching { call.cancel() } }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isActive) cont.resume(response) else runCatching { response.close() }
            }
        })
    }
}
