package com.eleventv.tv.data.scrape

import com.eleventv.tv.data.model.AppText
import com.eleventv.tv.data.model.TextId
import com.eleventv.tv.data.model.text
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ScrapeFailure] 的结构约定：类别用于聚合、文案带片名参数。
 *
 * 这两条以前都靠字符串前缀维持（`reason.startsWith("TMDB 搜不到")`），
 * 换语言或改措辞就断；钉住它们的是「同类别必同类、文案里必须能取到片名」。
 */
class ScrapeFailureTest {

    @Test
    fun `同名不同片的两条搜不到归到同一类别`() {
        val a = ScrapeFailure.NotFound("蓝色星球")
        val b = ScrapeFailure.NotFound("蓝色星球 2")
        assertEquals(FailureCategory.NOT_FOUND, a.category)
        assertEquals(a.category, b.category)
    }

    @Test
    fun `请求失败归到网络类别并保留传输层原因`() {
        val cause = text(TextId.TMDB_BAD_CRED)
        val failure = ScrapeFailure.RequestFailed(cause)
        assertEquals(FailureCategory.NETWORK, failure.category)
        assertTrue("原因文案应带上传输层原因", failure.text().ids().contains(TextId.TMDB_BAD_CRED))
    }

    @Test
    fun `没有传输层原因时给出兜底文案而不是空`() {
        val failure = ScrapeFailure.RequestFailed(null)
        assertTrue(failure.text().ids().contains(TextId.MISS_NO_REASON))
    }

    @Test
    fun `详情失败带片名与原因`() {
        val failure = ScrapeFailure.DetailFailed("三体", text(TextId.TMDB_UNREACHABLE))
        assertEquals(FailureCategory.DETAIL, failure.category)
        val of = failure.text() as AppText.Of
        assertEquals(TextId.MISS_DETAIL, of.id)
        assertEquals("三体", of.args[0])
    }

    @Test
    fun `命中但无海报归到元数据类别`() {
        assertEquals(FailureCategory.NO_METADATA, ScrapeFailure.NoPosterOrScore("沙丘").category)
    }

    @Test
    fun `文件名没有可用标题归到搜不到`() {
        assertEquals(FailureCategory.NOT_FOUND, ScrapeFailure.NoTitle.category)
    }

    @Test
    fun `四个类别各有独立标签`() {
        val labels = FailureCategory.entries.map { it.label }
        assertEquals(labels.size, labels.distinct().size)
        labels.forEach { assertNotEquals(TextId.MISS_NONE, it) }
    }

    /** 把 [AppText] 里出现的所有 [TextId] 摊平（含嵌套参数与拼接段）。 */
    private fun AppText.ids(): List<TextId> = when (this) {
        is AppText.Of -> listOf(id) + args.filterIsInstance<AppText>().flatMap { it.ids() }
        is AppText.Count -> listOf(id) + args.filterIsInstance<AppText>().flatMap { it.ids() }
        is AppText.Join -> parts.flatMap { it.ids() }
        is AppText.Raw -> emptyList()
        AppText.None -> emptyList()
    }
}
