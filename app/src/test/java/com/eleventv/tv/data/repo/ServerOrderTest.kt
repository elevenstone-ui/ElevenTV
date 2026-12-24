package com.eleventv.tv.data.repo

import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.data.model.StorageProtocol
import org.junit.Assert.assertEquals
import org.junit.Test

/** 媒体来源显示顺序（2.4.17）的纯逻辑用例。 */
class ServerOrderTest {

    private fun server(id: String, name: String = id) = SmbServer(
        id = id, name = name, host = "192.168.1.10", share = "media",
        protocol = StorageProtocol.SMB,
    )

    @Test
    fun `新增服务器追加到末尾而不是按名称重排`() {
        val current = listOf(server("b", "B 盘"), server("a", "A 盘"))
        val added = upsertServerOrder(current, server("c", "C 盘"))
        assertEquals(listOf("b", "a", "c"), added.map { it.id })
    }

    @Test
    fun `编辑已有服务器保持原位`() {
        val current = listOf(server("b"), server("a"), server("c"))
        val edited = server("a", "改名了")
        val next = upsertServerOrder(current, edited)
        assertEquals(listOf("b", "a", "c"), next.map { it.id })
        assertEquals("改名了", next[1].name)
    }

    @Test
    fun `上移与下移交换相邻位置`() {
        val current = listOf(server("a"), server("b"), server("c"))
        assertEquals(listOf("b", "a", "c"), moveServerOrder(current, "b", -1).map { it.id })
        assertEquals(listOf("a", "c", "b"), moveServerOrder(current, "b", 1).map { it.id })
    }

    @Test
    fun `越界移动原样返回`() {
        val current = listOf(server("a"), server("b"))
        assertEquals(current, moveServerOrder(current, "a", -1))
        assertEquals(current, moveServerOrder(current, "b", 1))
        assertEquals(current, moveServerOrder(current, "missing", 1))
        assertEquals(current, moveServerOrder(current, "a", 0))
    }
}
