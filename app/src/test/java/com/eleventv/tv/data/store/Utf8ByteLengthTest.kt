package com.eleventv.tv.data.store

import org.junit.Assert.assertEquals
import org.junit.Test

/** 无分配 UTF-8 字节统计（2.4.4 / 审查 #7）与 `toByteArray().size` 逐样本等价。 */
class Utf8ByteLengthTest {

    @Test
    fun `matches UTF-8 encoded length for ASCII CJK emoji and malformed surrogates`() {
        val loneHigh = String(charArrayOf(0xD83D.toChar()))
        val loneLow = String(charArrayOf(0xDE00.toChar()))
        val samples = listOf(
            "",
            "a",
            "abc",
            "中文",
            "户",
            "😀",
            "a中😀b",
            "tab\tline\n",
            loneHigh,
            loneLow,
            "x" + loneHigh + "y",
            loneHigh + loneLow,
            "中文😀abc",
            "\u007F\u0080\u07FF\u0800",
        )
        for ((index, s) in samples.withIndex()) {
            assertEquals("样本 $index 字节数不符", s.toByteArray(Charsets.UTF_8).size, utf8ByteLength(s))
        }
    }

    @Test
    fun `matches for repeated mixed content`() {
        val s = buildString {
            repeat(300) { i ->
                append("片名$i ")
                append("Poster-")
                append(i)
                append("🎬\n")
            }
        }
        assertEquals(s.toByteArray(Charsets.UTF_8).size, utf8ByteLength(s))
    }
}
