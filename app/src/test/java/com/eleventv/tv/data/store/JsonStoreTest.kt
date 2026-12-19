package com.eleventv.tv.data.store

import com.eleventv.tv.data.util.PerfStats
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * [JsonStore] 的回归用例，重点是 P0-2：「读盘失败」不能被当成「文件损坏」。
 *
 * 纯 JVM：临时目录 + 注入的读取函数，不碰 Android 框架。
 * （`JsonStore` 的构造参数 `openRead` 就是为这类用例留的注入口，默认实现仍是 `file.readText()`。）
 */
class JsonStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val strings = ListSerializer(String.serializer())

    @Test
    fun `读盘抛异常时保留主文件 不产生 corrupt 并返回 fallback`() {
        val dir = tmp.newFolder("data-readfail")
        val file = File(dir, "servers.json")
        val original = """["keep-me"]"""
        file.writeText(original)

        // 模拟存储抖动 / EBUSY / 外置存储掉线：readText 抛 IOException
        val store = JsonStore(file) { throw IOException("模拟瞬时 IO 错误") }

        val got = store.read(strings, listOf("fallback"))

        assertEquals("读失败必须返回 fallback", listOf("fallback"), got)
        assertTrue("主文件必须还在", file.exists())
        assertEquals("主文件内容一个字节都不能动", original, file.readText())
        val corrupts = dir.listFiles { f -> f.name.endsWith(".corrupt") }.orEmpty()
        assertTrue("读失败不该留下 .corrupt 现场文件（那意味着好文件被 rename 走了）", corrupts.isEmpty())
    }

    @Test
    fun `读盘抛异常时不会用旧 bak 覆盖主文件`() {
        val dir = tmp.newFolder("data-readfail-bak")
        val file = File(dir, "playback.json")
        val original = """["newest"]"""
        file.writeText(original)
        // 存在一份「更旧」的备份：改动前的实现会拿它顶上并回写主文件
        File(dir, "playback.json.bak").writeText("""["older"]""")

        val store = JsonStore(file) { throw IOException("模拟瞬时 IO 错误") }
        store.read(strings, emptyList<String>())

        assertEquals("主文件不能被旧备份顶掉", original, file.readText())
    }

    @Test
    fun `正常读取仍然照旧`() {
        val dir = tmp.newFolder("data-ok")
        val file = File(dir, "settings.json")
        file.writeText("""["a","b"]""")
        val store = JsonStore(file)
        assertEquals(listOf("a", "b"), store.read(strings, emptyList<String>()))
    }

    @Test
    fun `文件不存在时返回 fallback 且不创建文件`() {
        val dir = tmp.newFolder("data-missing")
        val file = File(dir, "library.json")
        val store = JsonStore(file)
        assertEquals(listOf("fallback"), store.read(strings, listOf("fallback")))
        assertFalse("读不该顺手创建文件", file.exists())
    }

    @Test
    fun `delete 会一并删掉 bak`() {
        val dir = tmp.newFolder("data-delete")
        val file = File(dir, "track_prefs.json")
        file.writeText("""[]""")
        File(dir, "track_prefs.json.bak").writeText("""[]""")

        JsonStore(file).delete()

        assertFalse("主文件应被删除", file.exists())
        assertFalse("备份也要删，否则会留下再也不会被用到的孤儿副本", File(dir, "track_prefs.json.bak").exists())
    }

    @Test
    fun `写失败后不残留临时文件`() {
        val dir = tmp.newFolder("data-writefail")
        // 目标路径是非空目录 → 写入/替换必然失败
        val file = File(dir, "library.json").apply { mkdirs() }
        File(file, "keep").writeText("x")
        val store = JsonStore(file)

        assertFalse(store.write(strings, listOf("a")))

        assertFalse("失败的写入不能留下 .tmp 垃圾", File(dir, "library.json.tmp").exists())
    }

    @Test
    fun `流式写入的输出与标准 JSON 编码逐字节一致`() {
        PerfStats.reset()
        val dir = tmp.newFolder("data-stream")
        val file = File(dir, "library.json")
        val values = listOf("a", "中文海报", "line\nbreak", "quote\"", "tab\t")
        val store = JsonStore(file)

        assertTrue(store.write(strings, values))

        val expected = "[\"a\",\"中文海报\",\"line\\nbreak\",\"quote\\\"\",\"tab\\t\"]"
        assertEquals("流式编码必须产出与旧实现一致的 UTF-8 JSON", expected, file.readText())
        assertEquals(1L, PerfStats.count(PerfStats.KEY_WRITE_COUNT))
        assertEquals(file.length(), PerfStats.count(PerfStats.KEY_WRITE_BYTES))
        assertEquals(0L, PerfStats.count(PerfStats.KEY_WRITE_FAIL))
    }

    @Test
    fun `写失败计入失败计数而不是成功次数`() {
        PerfStats.reset()
        val dir = tmp.newFolder("data-fail-count")
        val file = File(dir, "library.json").apply { mkdirs() }
        File(file, "keep").writeText("x")
        val store = JsonStore(file)

        assertFalse(store.write(strings, listOf("a")))

        assertEquals(1L, PerfStats.count(PerfStats.KEY_WRITE_FAIL))
        assertEquals(0L, PerfStats.count(PerfStats.KEY_WRITE_COUNT))
    }

    /**
     * P1-6：备份必须「写临时文件 → fsync → 原子替换」，且不留 .tmp；主文件损坏时能从
     * 最新一份 .bak 恢复。
     */
    @Test
    fun `备份原子落盘且不留临时文件 主文件损坏后可恢复`() {
        val dir = tmp.newFolder("data-backup")
        val file = File(dir, "playback.json")
        val store = JsonStore(file)
        val bak = File(dir, "playback.json.bak")

        assertTrue(store.write(strings, listOf("v1")))
        assertTrue(store.backup())
        assertEquals("""["v1"]""", bak.readText())
        assertFalse("备份不应残留 .tmp", File(dir, "playback.json.bak.tmp").exists())

        // 再写一版再备份：.bak 被替换为最新内容
        assertTrue(store.write(strings, listOf("v2")))
        assertTrue(store.backup())
        assertEquals("""["v2"]""", bak.readText())
        assertFalse(File(dir, "playback.json.bak.tmp").exists())

        // 主文件损坏（截断/乱码）：read 走 quarantine + 从 .bak 恢复并原子回写主文件
        file.writeText("not-json")
        assertEquals(listOf("v2"), store.read(strings, emptyList<String>()))
        assertEquals("""["v2"]""", file.readText())
    }
}
