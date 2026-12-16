package com.eleventv.tv.data.nfs

/**
 * NFS 路径规范化与安全校验。
 *
 * NFSv3 的导出路径必须带前导 `/`（NAS 上通常写作 `/volume1/media`），而共享内相对路径
 * 不带。两者在旧模型里都塞在 `SmbServer.share` / `rootPath` 中：如果按 SMB 那套
 * `trim('/')` 处理导出路径，`/volume1/media` 会变成 `volume1/media`，MNT 立刻失败。
 * 所以导出路径与相对路径分开处理。
 */
object NfsPaths {

    /**
     * 规范化 NFS 导出路径：保证带一个前导 `/`、折叠重复斜杠、去掉末尾斜杠。
     *
     * `""` 保持空串（表示未填，由设置页校验/报错）；`"/"` 表示根导出。
     * 不做 `..` 折叠：导出路径由用户从 NAS 的 NFS 权限页面抄来，原样校验更安全。
     */
    fun normalizeExport(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val parts = trimmed.split('/').filter { it.isNotEmpty() }
        return if (parts.isEmpty()) "/" else "/" + parts.joinToString("/")
    }

    /**
     * 拆共享内相对路径。任何 `.` / `..` / NUL 段都视为非法并返回 null——
     * 绝不能把 `..` 发给 NAS，否则一个写路径就能逃出导出目录。
     */
    fun relativeComponents(path: String): List<String>? {
        val parts = path.split('/').filter { it.isNotEmpty() }
        if (parts.any { it == "." || it == ".." || it.indexOf('\u0000') >= 0 }) return null
        return parts
    }

    /** 规范化相对路径；非法（含 `..`）时抛 [IllegalArgumentException] */
    fun normalizeRelative(path: String): String =
        relativeComponents(path)?.joinToString("/")
            ?: throw IllegalArgumentException("invalid relative path: $path")
}
