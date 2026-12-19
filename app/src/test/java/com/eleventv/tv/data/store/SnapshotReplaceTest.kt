package com.eleventv.tv.data.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * [replaceSnapshotFile] 单测（2.3.10 / 审查 P3-2）：同目录原子覆盖替换，
 * 失败时旧目标文件原样保留（旧实现先 delete 再 rename 会把旧快照白删）。
 */
class SnapshotReplaceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `replaces existing snapshot without deleting it first`() {
        val dir = tmp.newFolder("replace-existing")
        val dest = File(dir, "library.db.bak")
        val part = File(dir, "library.db.bak.part")
        dest.writeText("OLD")
        part.writeText("NEW")
        assertTrue(replaceSnapshotFile(part, dest))
        assertEquals("新快照覆盖旧快照", "NEW", dest.readText())
        assertFalse("临时文件被移走", part.exists())
    }

    @Test
    fun `creates destination when it does not exist yet`() {
        val dir = tmp.newFolder("replace-new")
        val dest = File(dir, "out.db")
        val part = File(dir, "out.db.part")
        part.writeText("DATA")
        assertTrue(replaceSnapshotFile(part, dest))
        assertEquals("DATA", dest.readText())
    }

    @Test
    fun `missing tmp fails and keeps old destination intact`() {
        val dir = tmp.newFolder("replace-missing")
        val dest = File(dir, "keep.db")
        val part = File(dir, "keep.db.part")
        dest.writeText("OLD-GOOD")
        assertFalse(replaceSnapshotFile(part, dest))
        assertTrue("旧快照必须原样保留", dest.exists())
        assertEquals("OLD-GOOD", dest.readText())
    }
}
