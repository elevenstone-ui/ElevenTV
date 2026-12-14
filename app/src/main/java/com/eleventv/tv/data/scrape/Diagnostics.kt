package com.eleventv.tv.data.scrape

import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.data.model.AppText
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.TextId
import com.eleventv.tv.data.model.text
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

        items
    }
}
