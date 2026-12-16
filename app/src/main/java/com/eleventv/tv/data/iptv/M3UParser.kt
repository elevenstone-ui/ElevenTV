package com.eleventv.tv.data.iptv

import java.security.MessageDigest

/**
 * M3U 播放列表解析。
 *
 * 纯逻辑层，不碰任何 Android 框架——[parseM3U] 是喂进文本、吐回频道列表的纯函数，
 * 这样 JVM 单测能直接灌一段样例 M3U 断言结果，不用起真机或真网。
 *
 * ## M3U 长什么样
 *
 * 一行 `#EXTM3U` 起头，之后每个频道是两行：
 * ```
 * #EXTINF:-1 tvg-id="CCTV1.official" tvg-name="CCTV-1" tvg-logo="https://..." group-title="China",CCTV-1
 * http://example.com/cctv1.m3u8
 * ```
 * `#EXTINF` 行里逗号前是属性串，逗号后是台名；紧跟着的非注释行就是流 URL。
 *
 * 属性解析对引号、`=` 后的 `+`/空格等脏数据都做了兜底：解析不出的字段给空串，
 * 不因为某行写得难看就让整张列表解析失败。
 */
object M3UParser {

    /**
     * 属性正则提到 object 级：原来写在 `parseAttrs` 里，**每个频道都 new 一个 Regex**。
     * 一份 iptv-org 全球源上万条频道就是上万个正则对象，外加每个都要重新编译一次模式串，
     * 解析大列表时这部分开销比匹配本身还大。Regex 是不可变的，全局共用安全。
     */
    private val ATTR_PATTERN = Regex("""([a-zA-Z][\w-]*)\s*=\s*(?:"([^"]*)"|(\S+))""")

    /**
     * 无 `#EXTINF` 裸行是否像一条流地址：`scheme://...` 或 `/绝对路径`。
     *
     * 以前任何非注释行都收成频道，于是源站返回 200 HTML 错误页时 `<html>`、`<body>`、
     * `502 Bad Gateway` 每一行都会变成「一个频道」，UI 满屏假台、也识别不出坏响应。
     */
    private val STREAM_URL = Regex("""^[a-zA-Z][a-zA-Z0-9+.\-]*://\S+$""")

    /**
     * SHA-1 实例复用。`MessageDigest` 不是线程安全的，而解析既可能发生在 IO 线程
     * （刷新源）也可能发生在测试线程，所以按线程各持一份，用 `reset()` 复用。
     */
    private val DIGEST: ThreadLocal<MessageDigest> =
        ThreadLocal.withInitial { MessageDigest.getInstance("SHA-1") }

    /** 解析整段 M3U 文本，返回按出现顺序排列的频道列表。空文本 / 无有效条目返回空列表。 */
    fun parseM3U(text: String): List<LiveChannel> {
        if (text.isBlank()) return emptyList()

        val lines = text.lineSequence()
        val out = ArrayList<LiveChannel>()
        // 按 id（name|url）去重：iptv-org 等源里同一台经常出现在多个分组下
        // （台名、流 URL 相同、group-title 不同），解析出的 id 会撞。
        // 下游 UI 拿 id 当 LazyColumn 的 key，撞 key 会直接抛 IllegalArgumentException 崩列表。
        // 保留首次出现，丢弃完全相同的后续条目——它们对起播毫无区别，只贡献重复行。
        val seen = HashSet<String>()

        var pending: Extinf? = null
        for (line in lines) {
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> continue

                trimmed.startsWith("#EXTM3U", ignoreCase = true) -> continue

                trimmed.startsWith("#", ignoreCase = true) -> {
                    when {
                        trimmed.startsWith("#EXTINF", ignoreCase = true) ->
                            pending = parseExtinf(trimmed)

                        // 条目级指令：夹在 #EXTINF 与流 URL 之间，**不能清 pending**。
                        // 早期实现一刀切置空，导致 VLC/Kodi 导出的「#EXTINF → #EXTVLCOPT → URL」
                        // 丢掉台名/分组/台标，URL 行走兜底分支把整条流地址当台名显示。
                        trimmed.startsWith("#EXTGRP", ignoreCase = true) -> {
                            val grp = trimmed.substringAfter(':', "").trim()
                            if (grp.isNotEmpty()) {
                                pending = pending?.copy(group = grp)
                            }
                        }

                        // 播放器私有参数（UA / Referer / KODIPROP）：忽略内容，但要保留条目
                        trimmed.startsWith("#EXTVLCOPT", ignoreCase = true) -> Unit
                        trimmed.startsWith("#KODIPROP", ignoreCase = true) -> Unit

                        // 其它指令（#EXT-X-* 分段标记、裸 # 注释等）：按「下一段开始」处理，
                        // 清空暂存，避免和后面那条流 URL 错配到别的条目上
                        else -> pending = null
                    }
                }

                else -> {
                    // 非注释行 = 流 URL。没有暂存 EXTINF 时给个兜底名字，仍收进来。
                    val meta = pending
                    pending = null
                    if (meta == null && !looksLikeStreamUrl(trimmed)) {
                        // 没有 EXTINF 的裸行只有像流地址才收（HTML 错误页的标签/文案行直接跳过）
                        continue
                    }
                    val name = meta?.name?.ifBlank { trimmed } ?: trimmed
                    val id = channelId(name, trimmed)
                    if (!seen.add(id)) continue // 同 (name|url) 已收过：跳过，保证 key 唯一
                    out += LiveChannel(
                        id = id,
                        name = name,
                        logo = meta?.logo ?: "",
                        group = meta?.group ?: "",
                        language = meta?.language ?: "",
                        tvgId = meta?.tvgId ?: "",
                        url = trimmed,
                    )
                }
            }
        }
        return out
    }

    private fun looksLikeStreamUrl(s: String): Boolean =
        s.startsWith("/") || STREAM_URL.matches(s)

    /**
     * 一个 `#EXTINF` 行解析出的暂存元数据。
     *
     * 是 `data class`：`#EXTGRP:分组` 出现在 `#EXTINF` 之后时，要在暂存条目上
     * `copy(group = ...)` 补分组，而不是把整条元数据丢掉。
     */
    private data class Extinf(
        val name: String,
        val logo: String,
        val group: String,
        val language: String,
        val tvgId: String,
    )

    /**
     * 解析一行 `#EXTINF`。
     *
     * 台名取最后一个逗号之后的部分（前面全是属性），没有逗号则整行去掉前缀当台名。
     * 属性用「`key="value"`」或「`key=value`」两种写法都接，值里带引号/空格/加号都不炸。
     */
    private fun parseExtinf(line: String): Extinf {
        // 外层 when 已保证 line 以 "#EXTINF"（大小写不敏感）开头，直接截掉 7 字符指令名。
        // 剩下形如 ":-1 tvg-name=...,台名" 或 " ,台名"（前面的 :-1 时长会被 parseAttrs 忽略）。
        val afterDirective = line.substring(7)

        // 台名：最后一个逗号之后。属性值里偶尔也含逗号，但 iptv-org 的 group/台名不埋逗号，
        // 取最后一个逗号是社区里最稳的切法。
        val comma = afterDirective.lastIndexOf(',')
        val (attrs, name) = if (comma >= 0) {
            afterDirective.substring(0, comma) to afterDirective.substring(comma + 1)
        } else {
            "" to afterDirective.trim() // 极端情况：连属性都没有
        }

        val attrMap = parseAttrs(attrs)
        return Extinf(
            name = attrMap["tvg-name"]?.ifBlank { name.trim() } ?: name.trim(),
            logo = attrMap["tvg-logo"].orEmpty(),
            group = attrMap["group-title"].orEmpty(),
            language = attrMap["tvg-language"].orEmpty(),
            tvgId = attrMap["tvg-id"].orEmpty(),
        )
    }

    /**
     * 解析属性串为键值表。同时支持 `key="value"` 与 `key=value`。
     *
     * 两种写法的能力**不一样**，这里按 M3U 规范如实说明：
     * - 带引号：值里可以有空格，`group-title="News & More"` 完整取到；
     * - 不带引号：`(\S+)` 遇空白即止，`group-title=News & More` 只能取到 `News`。
     *
     * 规范要求属性值必须加引号，脏数据里出现的无引号值一律是残缺的；为了宽容它把
     * 正则放宽成「吃到下一个 key= 之前」反而会把后面整段属性吞进同一个值，
     * 得不偿失。所以保持严格，只保证不炸、不把整张列表解析失败。
     */
    private fun parseAttrs(attrs: String): Map<String, String> {
        if (attrs.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (m in ATTR_PATTERN.findAll(attrs)) {
            val key = m.groupValues[1].lowercase()
            // 两个捕获组互斥：值带引号时 group2 取引号内内容、group3 为空；
            // 值不带引号时 group2 为空、group3 取整段非空白。优先带引号的。
            val quoted = m.groupValues[2]
            val plain = m.groupValues[3]
            result[key] = if (quoted.isNotEmpty()) quoted else plain
        }
        return result
    }

    /** 稳定 id：`sha1(name|url)` 前 16 位十六进制，与 `Scanner.stableId` 同款。 */
    fun channelId(name: String, url: String): String {
        val key = "$name|$url"
        val md: MessageDigest = DIGEST.get()
        md.reset()
        val digest = md.digest(key.toByteArray(Charsets.UTF_8))
        val hex = "0123456789abcdef"
        return buildString(16) {
            digest.take(8).forEach { b ->
                val v = b.toInt() and 0xFF
                append(hex[v ushr 4])
                append(hex[v and 0x0F])
            }
        }
    }
}
