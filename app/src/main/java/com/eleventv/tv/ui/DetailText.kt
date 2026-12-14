package com.eleventv.tv.ui

/**
 * 详情页几段文字的去重判定。
 *
 * 刮削源（TMDB 尤其明显）经常把整剧简介原样塞进每一季的季简介，详情页上就会
 * 连着显示两遍一模一样的段落。判定时忽略空白差异——只差换行/缩进的两段文字，
 * 在屏幕上就是同一段话；真写了不同内容（季单独简介）才照常显示。
 */
object DetailText {

    /**
     * 该显示哪段季简介；返回 null 表示不用显示。
     *
     * @param overview 整剧简介（页面上已经显示过的那段）
     * @param seasonOverview 当季简介
     */
    fun seasonOverview(overview: String?, seasonOverview: String?): String? {
        val season = seasonOverview?.takeIf { it.isNotBlank() } ?: return null
        if (normalize(season) == normalize(overview)) return null
        return season
    }

    private fun normalize(text: String?): String? =
        text?.filterNot { it.isWhitespace() }?.takeIf { it.isNotEmpty() }
}
