package com.eleventv.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 钉住 [ImageCache] 的两个数量级，防止以后「顺手调大一点」把电视存储吃光。
 *
 * 背景：Coil 2.x **默认没有磁盘缓存**，冷启动每张海报都要重下 + 重解码，
 * 列表滚动卡顿主要来自这里。2.1.91 显式挂上 256MB 磁盘缓存后，
 * 这几个数字就变成了有成本的决策——不再是「加个开关」那么简单：
 * 磁盘 2GB 会挤占系统更新空间，内存 50% 会和 4K 解码器抢。
 */
class ImageCacheTest {

    @Test
    fun `缓存目录必须是相对目录名，不能被配成绝对路径`() {
        assertFalse("目录名不能含路径分隔符：${ImageCache.DIR_NAME}", ImageCache.DIR_NAME.contains('/'))
        assertFalse("目录名不能含反斜杠：${ImageCache.DIR_NAME}", ImageCache.DIR_NAME.contains('\\'))
        assertTrue("目录名不能为空", ImageCache.DIR_NAME.isNotBlank())
    }

    @Test
    fun `磁盘缓存落在 64MB 到 1GB 之间`() {
        val mb = ImageCache.DISK_MAX_BYTES / (1024 * 1024)
        assertTrue("磁盘缓存 ${mb}MB 小于 64MB，装不下一个媒体库", mb >= 64)
        assertTrue("磁盘缓存 ${mb}MB 超过 1GB，会挤占电视的 /data 空间", mb <= 1024)
    }

    @Test
    fun `256MB 至少能装下两千张常规海报`() {
        // w500 海报约 40~80KB，按 80KB 保守估
        val posters = ImageCache.DISK_MAX_BYTES / (80L * 1024)
        assertTrue("只能装 $posters 张海报，覆盖不了一个中等媒体库", posters >= 2000)
    }

    @Test
    fun `内存缓存比例要低于 Coil 默认的 25%`() {
        // 默认 0.25 在 2GB 机型上和 4K 解码器抢内存；这里刻意收到 0.20
        assertTrue("内存比例 ${ImageCache.MEMORY_PERCENT} 太小，列表滚动会频繁重解码", ImageCache.MEMORY_PERCENT >= 0.10)
        assertTrue("内存比例 ${ImageCache.MEMORY_PERCENT} 不低于 Coil 默认值，等于没调", ImageCache.MEMORY_PERCENT < 0.25)
    }

    @Test
    fun `缓存目录名与版本升级无关，不能带版本号`() {
        // 带版本号会让每次升级都白丢整个缓存
        assertEquals(false, ImageCache.DIR_NAME.any { it.isDigit() })
    }

    @Test
    fun `目录占用递归统计文件大小，不存在的目录按 0 算`() {
        val dir = java.nio.file.Files.createTempDirectory("image-cache-test").toFile()
        try {
            assertEquals(0L, ImageCache.dirBytes(java.io.File(dir, "missing")))
            assertEquals(0L, ImageCache.dirBytes(dir))
            val sub = java.io.File(dir, "sub").apply { mkdirs() }
            java.io.File(dir, "a.bin").writeBytes(ByteArray(100))
            java.io.File(sub, "b.bin").writeBytes(ByteArray(50))
            assertEquals(150L, ImageCache.dirBytes(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `字节格式化按 1024 进制并保留一位小数`() {
        assertEquals("0 B", ImageCache.formatBytes(0))
        assertEquals("1023 B", ImageCache.formatBytes(1023))
        assertEquals("1.0 KB", ImageCache.formatBytes(1024))
        assertEquals("1.5 MB", ImageCache.formatBytes(1024L * 1024 * 3 / 2))
        assertEquals("2.0 GB", ImageCache.formatBytes(2L * 1024 * 1024 * 1024))
        assertEquals("0 B", ImageCache.formatBytes(-5))
    }

    @Test
    fun `列表卡片海报档次收敛到 w342`() {
        assertEquals(
            "https://image.tmdb.org/t/p/w342/abc.jpg",
            ImageCache.cardPosterUrl("https://image.tmdb.org/t/p/w500/abc.jpg"),
        )
        assertEquals(
            "https://image.tmdb.org/t/p/w342/abc.jpg",
            ImageCache.cardPosterUrl("https://image.tmdb.org/t/p/original/abc.jpg"),
        )
        assertEquals(
            "https://image.tmdb.org/t/p/w342/abc.jpg",
            ImageCache.cardPosterUrl("https://image.tmdb.org/t/p/w780/abc.jpg"),
        )
    }

    @Test
    fun `cardPosterUrl 兼容自建图片反代前缀`() {
        assertEquals(
            "https://img.proxy.example/t/p/w342/abc.jpg",
            ImageCache.cardPosterUrl("https://img.proxy.example/t/p/w500/abc.jpg"),
        )
    }

    @Test
    fun `cardPosterUrl 不改非 TMDB 地址与空串`() {
        val douban = "https://img1.doubanio.com/view/photo/s_ratio_poster/public/p123.jpg"
        assertEquals(douban, ImageCache.cardPosterUrl(douban))
        assertEquals("", ImageCache.cardPosterUrl(""))
    }

    @Test
    fun `cardPosterUrl 不误伤尺寸段后没有斜杠的地址`() {
        val weird = "https://example.com/t/p/w500x/abc.jpg"
        assertEquals(weird, ImageCache.cardPosterUrl(weird))
    }
}
