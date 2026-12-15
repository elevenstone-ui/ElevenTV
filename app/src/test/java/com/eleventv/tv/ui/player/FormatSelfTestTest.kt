package com.eleventv.tv.ui.player

import com.eleventv.tv.data.scan.FilenameParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 应用内「播放格式兼容性测试」的自检用例。 */
class FormatSelfTestTest {

    @Test
    fun `内置自检全部通过`() {
        val result = FormatSelfTest.run()
        assertTrue("自检失败：${result.failures}", result.ok)
        assertEquals(result.total, result.passed)
        assertEquals(32, result.total)
    }

    @Test
    fun `自检覆盖全部扫描扩展名`() {
        // 自检样本如果漏了某个内置扩展名，以后新增格式时容易忘记补用例；
        // 直接核对样本覆盖集合，保证 16 个扩展名全在。
        val covered = FormatSelfTest.coveredContainers
        for (ext in FilenameParser.VIDEO_EXTENSIONS) {
            assertTrue("扩展名 $ext 没有自检样本", ext in covered)
        }
    }
}
