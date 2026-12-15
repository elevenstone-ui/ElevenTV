package com.eleventv.tv.data.repo

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * `tvshow.nfo` 目录归属判定的纯逻辑回归（B-02）。
 *
 * 分季存放的多季剧集，视频文件的直接父目录是 `Season 1` / `Season 2`，
 * 公共上层目录 `TV/剧名` 自己并不直接放视频文件——旧实现只看这一层导致
 * 所有分季剧集都静默跳过 `tvshow.nfo` 导出。
 */
class NfoExportOwnersTest {

    private val s1 = "s1|media|"
    private val s2 = "s2|tv|"

    @Test
    fun `分季存放的单部剧集归属正确`() {
        val owners = mapOf(
            "${s1}TV/剧名/Season 1" to setOf("show-1"),
            "${s1}TV/剧名/Season 2" to setOf("show-1"),
        )
        assertEquals(setOf("show-1"), nfoShowDirOwners(owners, "s1", "media", "TV/剧名"))
    }

    @Test
    fun `同一目录下混有两部剧时返回两个归属 不能安全写 tvshow`() {
        val owners = mapOf(
            "${s1}TV/剧名/Season 1" to setOf("show-1"),
            "${s1}TV/剧名/Season 2" to setOf("show-2"),
        )
        assertEquals(setOf("show-1", "show-2"), nfoShowDirOwners(owners, "s1", "media", "TV/剧名"))
    }

    @Test
    fun `视频直接放在剧集目录时也算归属`() {
        val owners = mapOf("${s1}TV/剧名" to setOf("show-1"))
        assertEquals(setOf("show-1"), nfoShowDirOwners(owners, "s1", "media", "TV/剧名"))
    }

    @Test
    fun `同名前缀的其它目录不能算进来`() {
        // TV/剧名2 不是 TV/剧名 的下层目录：前缀匹配必须带 `/` 边界
        val owners = mapOf(
            "${s1}TV/剧名/Season 1" to setOf("show-1"),
            "${s1}TV/剧名2" to setOf("show-2"),
        )
        assertEquals(setOf("show-1"), nfoShowDirOwners(owners, "s1", "media", "TV/剧名"))
    }

    @Test
    fun `其它服务器与共享的同名目录不互相影响`() {
        val owners = mapOf(
            "${s1}TV/剧名/Season 1" to setOf("show-1"),
            "${s2}TV/剧名/Season 1" to setOf("show-9"),
        )
        assertEquals(setOf("show-1"), nfoShowDirOwners(owners, "s1", "media", "TV/剧名"))
        assertEquals(setOf("show-9"), nfoShowDirOwners(owners, "s2", "tv", "TV/剧名"))
    }

    @Test
    fun `没有任何目录归属时返回空集`() {
        assertEquals(emptySet<String>(), nfoShowDirOwners(emptyMap(), "s1", "media", "TV/剧名"))
    }
}
