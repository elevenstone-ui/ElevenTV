package com.eleventv.tv.data.webdav

import java.net.URI
import java.util.Locale

/**
 * WebDAV 重定向安全策略。
 *
 * ## 为什么不能直接 `URI.resolve` 后继续跟
 *
 * `WebDavStorage` 每次跟随跳转都会用 `server.davAuthHeader()` 重新构造
 * `Authorization: Basic ...` 请求头。如果服务器返回
 * `Location: http://evil.example/x` 或者被中间人改写成别的地址，调用方会老老实实
 * 把 NAS 的用户名密码（Base64 只是编码不是加密）发给新主机；从 HTTPS 跳到 HTTP
 * 更会把后续请求直接明文暴露。旧实现只限制了跳转次数（`hop < 2`），没有校验目标。
 *
 * 这里只允许三类跳转：
 * 1. **同主机**（忽略大小写）：跨主机一律拒绝；URL 里带 userinfo 也拒绝，避免
 *    把凭据拼进 URL 或被拿去当作另一套身份的入口；
 * 2. **不降级**：`https → http` 拒绝；`http → https` 允许（NAS 常把 5005 升级跳 5006）；
 * 3. **同协议不跨端口**：`http:5005 → http:5006` 等于换了一个服务，仍有凭据外泄
 *    风险，拒绝；`http → https` 的端口变化属于升级，例外放行。
 *
 * 非 http(s) 协议（`javascript:`、`file:` 等）或解析不出来的 Location 直接忽略，
 * 与旧行为一致（不跟、也不崩）。
 */
internal object DavRedirectPolicy {

    sealed interface Result {
        /** 校验通过，跟随到 [url]（已解析成绝对地址） */
        data class Follow(val url: String) : Result

        /** 目标违反上述任一规则，调用方必须中止并报错，不能继续携带凭据请求 */
        data class Unsafe(val target: String) : Result

        /** 空 Location / 非法 URI / 非 http(s) 协议：不跟随（按原响应继续处理） */
        data object Ignore : Result
    }

    fun resolve(currentUrl: String, location: String): Result {
        val current = runCatching { URI(currentUrl) }.getOrNull() ?: return Result.Ignore
        val loc = location.trim()
        if (loc.isEmpty()) return Result.Ignore
        val next = runCatching { current.resolve(loc) }.getOrNull() ?: return Result.Ignore
        val nextScheme = next.scheme?.lowercase(Locale.ROOT) ?: return Result.Ignore
        if (nextScheme != "http" && nextScheme != "https") return Result.Ignore
        val currentScheme = current.scheme?.lowercase(Locale.ROOT)
        val target = next.toString()

        // 1. URL 带 userinfo：`http://user:pass@host/` 这种形态一律不跟
        if (!next.userInfo.isNullOrEmpty()) return Result.Unsafe(target)

        // 2. 跨主机 / 主机解析失败：Basic 凭据不能跟着走
        val currentHost = hostOf(current)
        val nextHost = hostOf(next)
        if (currentHost.isNullOrEmpty() || nextHost.isNullOrEmpty() || currentHost != nextHost) {
            return Result.Unsafe(target)
        }

        // 3. 禁止 HTTPS 降级到 HTTP
        if (currentScheme == "https" && nextScheme == "http") return Result.Unsafe(target)

        // 4. 同协议换端口 = 换服务，拒绝；http → https 升级（任意端口）放行
        if (currentScheme == nextScheme && effectivePort(current) != effectivePort(next)) {
            return Result.Unsafe(target)
        }
        return Result.Follow(target)
    }

    /** `URI.host` 对含下划线等非 RFC 主机名会返回 null，用 authority 兜底解析 */
    private fun hostOf(uri: URI): String? {
        uri.host?.let { return it.lowercase(Locale.ROOT) }
        val authority = uri.rawAuthority ?: return null
        val hostPort = authority.substringAfterLast('@')
        val host = if (hostPort.startsWith("[")) {
            hostPort.substringBefore(']') + "]"
        } else {
            hostPort.substringBefore(':')
        }
        return host.lowercase(Locale.ROOT)
    }

    private fun effectivePort(uri: URI): Int {
        if (uri.port != -1) return uri.port
        return when (uri.scheme?.lowercase(Locale.ROOT)) {
            "https" -> 443
            "http" -> 80
            else -> -1
        }
    }
}
