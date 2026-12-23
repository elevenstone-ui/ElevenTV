package com.eleventv.tv.data.local

import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.data.storage.RemoteEntry
import com.eleventv.tv.data.storage.RemoteStorage
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * 本地 / USB 存储（2.4.16）。
 *
 * 与 SMB / WebDAV / NFS 走同一个 [RemoteStorage] 抽象：扫描、NFO 导入导出、外挂字幕
 * 目录列举全部复用现有流程，只是把「网络请求」换成 `java.io.File`。播放不走这里——
 * Media3 的 `FileDataSource` 直接读文件。
 *
 * 根目录取 [SmbServer.localRootPath]（即 `host` 字段存绝对路径），相对路径都相对它解析；
 * 所有路径解析都会做 canonical 检查，拒绝 `..` 或符号链接跳出根目录。
 */
class LocalStorage(private val server: SmbServer) : RemoteStorage {

    private val root: String = server.localRootPath

    override val label: String get() = "本地 · $root"

    override fun list(path: String): List<RemoteEntry> {
        val dir = LocalPaths.resolve(root, path)
        if (!dir.exists()) throw IOException("目录不存在：${dir.path}")
        if (!dir.isDirectory) throw IOException("不是目录：${dir.path}")
        val children = dir.listFiles() ?: throw IOException("无权限读取目录：${dir.path}")
        return children.map { f ->
            val isDir = f.isDirectory
            RemoteEntry(
                name = f.name,
                isDirectory = isDir,
                sizeBytes = if (isDir) 0L else f.length(),
                modifiedAt = f.lastModified(),
                // 本地文件系统没有可靠的「创建时间」：用 mtime 兜底，至少不会让
                // 「最近添加」全部归零
                createdAt = f.lastModified(),
            )
        }
    }

    override fun read(path: String, maxBytes: Int): ByteArray {
        val f = LocalPaths.resolve(root, path)
        if (!f.isFile) throw IOException("文件不存在：${f.path}")
        val len = f.length()
        if (len > maxBytes) throw IOException("文件过大：$len 字节（上限 $maxBytes）")
        return f.inputStream().use { input ->
            // 多读 1 字节判断文件是否在读取期间变大，避免超过上限
            val buf = ByteArray(maxBytes + 1)
            var off = 0
            while (off < buf.size) {
                val n = input.read(buf, off, buf.size - off)
                if (n <= 0) break
                off += n
            }
            if (off > maxBytes) throw IOException("文件过大：超过 $maxBytes 字节")
            buf.copyOf(off)
        }
    }

    override fun write(path: String, bytes: ByteArray) {
        val f = LocalPaths.resolve(root, path)
        val parent = f.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw IOException("无法创建目录：${parent.path}")
        }
        FileOutputStream(f).use { it.write(bytes) }
    }

    override fun close() = Unit
}

/** 本地存储路径工具（纯 JVM 可测） */
object LocalPaths {

    /** 候选卷扫描根：内部存储固定在前，其余为常见 U 盘 / SD 卡挂载点 */
    private val VOLUME_ROOTS = listOf("/storage", "/mnt/media_rw", "/mnt/usb")

    /**
     * 规范化用户输入的本地目录：去首尾空白、统一斜杠、折叠重复斜杠、去末尾斜杠
     * （根目录 `/` 保留）。空串返回空串。
     */
    fun normalize(input: String): String {
        val t = input.trim().replace('\\', '/')
        if (t.isEmpty()) return ""
        val collapsed = t.replace(Regex("/+"), "/")
        return if (collapsed.length > 1) collapsed.trimEnd('/') else collapsed
    }

    /**
     * 把共享内相对路径解析成根目录下的 [File]。
     *
     * @throws IOException 根目录未配置、路径越界（`..` 或符号链接指向根外）
     */
    fun resolve(root: String, relPath: String): File {
        val normalizedRoot = normalize(root)
        if (normalizedRoot.isEmpty()) throw IOException("本地目录未设置")
        val base = File(normalizedRoot).canonicalFile
        val raw = relPath.trim().replace('\\', '/')
        if (raw.startsWith("/")) throw IOException("路径越界：$relPath")
        val clean = raw.trim('/')
        if (clean.isEmpty()) return base
        val target = File(base, clean).canonicalFile
        val basePath = base.path
        if (target != base && !target.path.startsWith(basePath + File.separator)) {
            throw IOException("路径越界：$relPath")
        }
        return target
    }

    /** 本地存储中相对路径对应的绝对文件（播放、字幕等链路用） */
    fun fileFor(server: SmbServer, relPath: String): File =
        resolve(server.localRootPath, relPath)

    /**
     * 探测设备上可用的本地存储卷。
     *
     * 内部存储 `/storage/emulated/0` 排最前；再扫 `/storage`、`/mnt/media_rw`、`/mnt/usb`
     * 下的挂载目录（U 盘 / SD 卡，排除 `emulated` / `self` / `sdcard` 这类别名）。
     * 返回规范化后的绝对路径，按出现顺序去重；目录不存在（没权限时也列不出来）就不返回。
     */
    fun detectVolumes(
        internalPath: String = "/storage/emulated/0",
        scanRoots: List<String> = VOLUME_ROOTS,
    ): List<String> {
        val out = LinkedHashSet<String>()
        val internal = File(internalPath)
        if (runCatching { internal.isDirectory }.getOrDefault(false)) {
            out += normalize(internal.absolutePath)
        }
        for (rootPath in scanRoots) {
            val root = File(rootPath)
            val children = runCatching { root.listFiles() }.getOrNull() ?: continue
            for (child in children.sortedBy { it.name }) {
                val name = child.name
                if (name in ALIAS_NAMES) continue
                if (!runCatching { child.isDirectory }.getOrDefault(false)) continue
                out += normalize(child.absolutePath)
            }
        }
        return out.toList()
    }

    private val ALIAS_NAMES = setOf("emulated", "self", "sdcard")
}
