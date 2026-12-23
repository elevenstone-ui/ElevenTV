package com.eleventv.tv.data.scrape

import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.data.model.AppText
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.TextId
import com.eleventv.tv.data.model.text
import com.eleventv.tv.data.scrape.Http.arr
import com.eleventv.tv.data.scrape.Http.obj
import com.eleventv.tv.data.scrape.Http.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 刮削网络诊断。
 *
 * 「刮削失败」一句提示没法定位问题——DNS、TMDB 探活、TMDB 搜索、
 * 海报 CDN、豆瓣图片 CDN、豆瓣 API、fanart 是互相独立的链路，任何一段断
 * 都会表现成同一个样子。这里逐项实测并给出人话结论。
 *
 * 尤其不能只靠 `/configuration` 探活就判定「TMDB 正常」：刮削第一步走的是
 * `/search/movie`，两者凭证池相同但限流/权限/返回结构都可能不同。
 *
 * 文案是 [AppText]（资源键 + 参数），由诊断页按当前界面语言渲染——这一页
 * 原先整页中文写死在数据层，切英文后仍是中文。
 */
object ScrapeDiagnostics {

    data class Item(val name: AppText, val ok: Boolean, val detail: AppText)

    suspend fun run(settings: AppSettings): List<Item> = withContext(Dispatchers.IO) {
        val items = mutableListOf<Item>()
        // 2.4.10 审查 P3-9：在发起任何诊断探测前快照使用期的图片失败记录（与成功时间），
        // 否则 3/3b/4 探测自身的失败会写进 Http.imageHostFailures 并顶掉真实使用期失败。
        val imageFailuresBeforeProbe = Http.imageHostFailures
        val lastImageSuccessBeforeProbe = Http.lastImageSuccessAt

        // 1. DNS：两个 TMDB 域名都要能解出 IP
        for (host in listOf("api.tmdb.org", "image.tmdb.org")) {
            val ip = Http.resolveHost(host)
            items += Item(
                text(TextId.DIAG_DOH_NAME, host),
                ip != null,
                ip?.let { AppText.Raw(it) } ?: text(TextId.DIAG_DOH_FAIL),
            )
        }

        // 2. TMDB API（带凭证实发一次 /configuration）
        val tmdbReason = TmdbSource.probe(settings)
        items += Item(text(TextId.DIAG_TMDB_API), tmdbReason == null, tmdbReason ?: text(TextId.TMDB_PROBE_OK))

        // 2b. 刮削第一步：真正走 /search/movie。/configuration 通不代表搜索能返回条目，
        // 更不代表批量几百条不会 429。这一项把「请求失败」和「0 命中」分开报。
        val (searchOk, searchDetail) = TmdbSource.probeSearch(settings)
        items += Item(text(TextId.DIAG_TMDB_SEARCH), searchOk, searchDetail)

        // 3. 海报 CDN：用一张确定存在的官方图。
        // Http 的图片拦截器会在配了反代前缀时自动改写这个 URL，所以这里
        // 实测的就是「用户填的那个地址」通不通，不用另写一份探测逻辑。
        val proxy = settings.imageBaseUrl.trim()
        val (imgCode, _) = Http.getWithStatus("https://image.tmdb.org/t/p/w92/wwemzKWzjKYJFfCeiB57q3r4Bcm.png")
        items += Item(
            text(TextId.DIAG_TMDB_POSTER),
            imgCode in 200..299,
            AppText.Join(
                buildList {
                    add(
                        when {
                            imgCode in 200..299 -> text(TextId.DIAG_OK)
                            imgCode == 0 -> text(TextId.DIAG_CONNECT_SNI)
                            else -> text(TextId.DIAG_HTTP, imgCode)
                        },
                    )
                    add(
                        if (proxy.isBlank()) {
                            text(TextId.DIAG_NO_PROXY)
                        } else {
                            text(TextId.DIAG_PROXY, proxy)
                        },
                    )
                    if (imgCode !in 200..299 && proxy.isBlank()) {
                        add(text(TextId.DIAG_PROXY_HINT))
                    }
                },
            ),
        )

        // 3b. 豆瓣图片 CDN：豆瓣海报兜底依赖它可达；裸请求会被 418 拦，
        // 图片拦截器会补 UA/Referer，这里验证的就是实际加载路径。
        val (dbImgCode, _) = Http.getWithStatus(
            "https://img9.doubanio.com/view/photo/s_ratio_poster/public/p480747492.webp",
        )
        items += Item(
            text(TextId.DIAG_DOUBAN_IMG),
            dbImgCode in 200..299,
            when {
                dbImgCode in 200..299 -> text(TextId.DIAG_DOUBAN_IMG_OK)
                dbImgCode == 0 -> text(TextId.DIAG_CONNECT_FAIL)
                else -> text(TextId.DIAG_HTTP_418, dbImgCode)
            },
        )

        // 4. fanart.tv
        val fanartKey = settings.fanartApiKey.ifBlank { com.eleventv.tv.BuildConfig.FANART_API_KEY }
        if (fanartKey.isBlank()) {
            items += Item(text(TextId.DIAG_FANART), true, text(TextId.DIAG_FANART_SKIP))
        } else {
            val (fc, _) = Http.getWithStatus("https://webservice.fanart.tv/v3/movies/27205?api_key=$fanartKey")
            items += Item(
                text(TextId.DIAG_FANART),
                fc in 200..299,
                when {
                    fc in 200..299 -> text(TextId.DIAG_OK)
                    fc == 0 -> text(TextId.DIAG_CONNECT_FAIL)
                    else -> text(TextId.DIAG_HTTP_401, fc)
                },
            )
        }

        // 4b. Fanart 图片 CDN（assets.fanart.tv，2.4.5）：手动候选里的 Fanart 图片走这个域名，
        // 它与 API 域名（webservice.fanart.tv）常被分别处置——API 通不代表图能显示。
        // 探测 URL 用 Fanart API 返回的真实候选（先请求轻量接口取第一张），这样路径
        // 一定存在、不会因为写死示例图路径失效而误报；API 不可达时退回域名连通性探测。
        // 2.4.10 审查 P3-8：未配置 Fanart Key 时与第 4 步一致显示「跳过」，不再误报连不上。
        if (fanartKey.isBlank()) {
            items += Item(text(TextId.DIAG_FANART_ASSETS), true, text(TextId.DIAG_FANART_SKIP))
        } else {
            val assetsUrl = fanartProbeAssetUrl(fanartKey)
            if (assetsUrl != null) {
                // 若已配置 Fanart 图片反代前缀，这里测的就是「改写后的地址」，与实际加载路径一致
                val (faCode, _) = Http.getWithStatus(assetsUrl)
                items += Item(
                    text(TextId.DIAG_FANART_ASSETS),
                    faCode in 200..399,
                    when {
                        faCode in 200..399 -> text(TextId.DIAG_OK)
                        faCode == 0 -> text(TextId.DIAG_CONNECT_FAIL)
                        else -> text(TextId.DIAG_HTTP, faCode)
                    },
                )
            } else {
                items += Item(
                    text(TextId.DIAG_FANART_ASSETS),
                    false,
                    text(TextId.DIAG_CONNECT_FAIL),
                )
            }
        }

        // 4c. 最近一次图片加载失败（2.4.5）：图片拦截器记录的失败域名与原因，
        // 让「Fanart 候选加入后显示占位」这类问题在诊断页能直接定位到具体域名。
        // 注意：成功加载（2xx）的域名会从记录里清掉，而诊断探测自身产生的失败会被
        // Http.getWithStatus 记入同一张表——所以必须用 run() 开头（任何探测之前）快照的
        // 使用期记录；同时只有「本次进程至少成功加载过一张图片」时才说「正常」，
        // 否则「无失败记录」会误导用户以为图片加载正常。
        val failures = imageFailuresBeforeProbe
        if (failures.isEmpty()) {
            val everLoaded = lastImageSuccessBeforeProbe > 0L
            items += Item(
                text(TextId.DIAG_FAILURE_REASON_FMT, "最近图片加载"),
                everLoaded,
                if (everLoaded) {
                    text(TextId.DIAG_NO_FAILURE)
                } else {
                    AppText.Raw("本次启动尚未成功加载过图片")
                },
            )
        } else {
            for ((host, reason) in failures) {
                items += Item(
                    text(TextId.DIAG_FAILURE_REASON_FMT, host),
                    false,
                    AppText.Raw(reason),
                )
            }
        }

        // 5. 豆瓣（中文补充源）
        val (dc, _) = Http.getWithStatus("https://movie.douban.com/j/subject_suggest?q=test", DoubanSource.headers)
        items += Item(
            text(TextId.DIAG_DOUBAN),
            dc in 200..299,
            when {
                dc in 200..299 -> text(TextId.DIAG_DOUBAN_OK)
                dc == 0 -> text(TextId.DIAG_CONNECT_FAIL)
                else -> text(TextId.DIAG_HTTP, dc)
            },
        )

        // 5b. Bangumi（2.4.16 动漫刮削源）：关闭时不发请求，直接说明已跳过
        if (!settings.bangumiScrapeEnabled) {
            items += Item(text(TextId.DIAG_BANGUMI), true, text(TextId.DIAG_BANGUMI_SKIP))
        } else {
            val (bgmOk, bgmCode) = BangumiSource.probe()
            items += Item(
                text(TextId.DIAG_BANGUMI),
                bgmOk,
                when {
                    bgmOk -> text(TextId.DIAG_OK)
                    bgmCode == 0 -> text(TextId.DIAG_CONNECT_FAIL)
                    else -> text(TextId.DIAG_HTTP, bgmCode)
                },
            )
        }

        items
    }

    /**
     * 取一张真实存在的 Fanart 图片 URL 作为 CDN 探测目标（2.4.5）。
     *
     * 优先用 Inception（TMDB 27205）的 Fanart 响应里的第一张候选；请求失败返回 null，
     * 由调用方按「连不上」处理。
     */
    private suspend fun fanartProbeAssetUrl(fanartKey: String): String? {
        if (fanartKey.isBlank()) return null
        val body = Http.getJson("https://webservice.fanart.tv/v3/movies/27205?api_key=$fanartKey")
            ?.obj() ?: return null
        val keys = listOf("moviebackground", "movieposter")
        for (key in keys) {
            val url = body.arr(key).orEmpty()
                .mapNotNull { it.obj()?.str("url") }
                .mapNotNull(::normalizeFanartUrl)
                .firstOrNull()
            if (url != null) return url
        }
        return null
    }
}
