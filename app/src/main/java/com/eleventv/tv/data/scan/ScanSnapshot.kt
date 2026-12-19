package com.eleventv.tv.data.scan

import kotlinx.serialization.Serializable

/**
 * 增量扫描快照：记录上一次成功扫描时每个目录的「指纹」与可直接回放的内容。
 *
 * 命中机制：下次扫描列出某目录 P 时，算出 P 的当前指纹（P 的直接文件签名 + 每个子目录的
 * 名字与 mtime）；与快照一致 → 说明 P 这层没变、且所有子目录的 mtime 都没变。
 * 目录 mtime 变了通常意味着该目录内部有增删，所以「子目录 mtime 全没变」≈「整棵子树没变」，
 * 于是可以回放快照、不再向下 list——这就是「库里没加新片时几乎零网络开销」的来源。
 *
 * 安全兜底：个别服务器不给目录 mtime（值恒为 0）。这种子目录无法据此判断内部有没有变，
 * 因此回放时必须逐个子目录检查 mtime：mtime>0 才跳过（内部确实没变），mtime==0 则照旧全量 list，
 * 最坏退回今天的行为，绝不漏扫新片。
 *
 * 指纹只依赖 [RemoteStorage.list] 返回的 name/sizeBytes/modifiedAt，协议无关，
 * 同一份快照对 SMB 和 WebDAV 都成立。
 */
@Serializable
data class ScanSnapshot(
    /** 快照格式版本；不匹配就整份作废、走全量 */
    val version: Int = VERSION,
    /**
     * 影响「哪些文件被接受」的设置签名（视频扩展名 + 最小体积）。
     * 用户改了视频扩展名或最小体积设置时，同一批文件里的「可接受文件」集合会变，
     * 指纹不再可信。读快照时若签名不匹配就整份作废、走全量——比漏扫或误跳安全。
     */
    val settingsSig: String = "",
    /** dirKey（`${serverId}|${share}|${dir}`）→ 该目录的快照 */
    val dirs: Map<String, DirSnapshot> = emptyMap(),
    /**
     * 上次全量检查时间（毫秒；2.3.10 / 审查 P3-3）：0 = 从未全检 / 默认。
     *
     * 只在旧 JSON 回退模式（SQLite 不可用）下有值——SQLite 模式该时间存在 `meta` 表。
     * 2.3.10 之前回退模式不存它，`lastFullCheckAt()` 恒 0 → 每次扫描都被判成
     * 「7 天全检到期」全量重扫；现在随快照 JSON 一起持久化，回退模式也能按周期增量扫描。
     */
    val lastFullCheckAt: Long = 0L,
) {
    /** 单个目录的可回放快照。 */
    @Serializable
    data class DirSnapshot(
        /** 指纹：直接文件签名 + 子目录(name:mtime) 的 SHA-1 摘要，命中即整棵子树不变 */
        val fingerprint: String,
        /** 该目录下被接受的视频文件（命中时直接回放，不再 list） */
        val files: List<SnapFile> = emptyList(),
        /** 子目录及其 mtime；回放时逐个按 mtime 判断能否跳 */
        val subDirs: List<SnapDir> = emptyList(),
        /**
         * 已成功读取过的 `.nfo` 文件（P-01）。
         *
         * 增量回放命中时指纹已保证本目录直接文件（含 `.nfo`）的 name/size/mtime 都没变，
         * 这些 NFO 的内容不会变，不必每次扫描都重新发起一次网络读取；只有不在表里
         * （首次开启 NFO 导入、或旧快照）的 `.nfo` 才需要读。表里只记读取成功的文件，
         * 读取失败的下一轮会重试。
         */
        val nfoFiles: List<SnapFile> = emptyList(),
        /**
         * 最近一次「整棵子树被完整校验」的时间（毫秒）；0 = 从未完整校验。
         *
         * 2.2.37 / M4：深层 TTL 回放只看这个时间（加上 [stableRounds]），不再向下 list。
         * 目录本身被列出而子目录只是叶子安全回放时刷新为本轮时间；若子目录里还有
         * 未完整校验的层级，则取子目录里最早的那个时间（最弱一环），绝不虚报。
         */
        val verifiedAt: Long = 0L,
        /**
         * 连续多少轮扫描该目录指纹与上一轮一致（M4）。
         *
         * 首次/指纹变化归零；每命中一轮 +1（封顶 [MAX_STABLE_ROUNDS]）。
         * 深层 TTL 回放要求子树根至少连续 [DEEP_REPLAY_STABLE_ROUNDS] 轮未变化，
         * 避免刚改完的目录立刻被 TTL 跳过。
         *
         * 2.3.3 / L3 写放大治理：封顶值取回放所需轮数（2），不再继续累加。
         * 之前累加到 1000 会让未变更目录的 stableRounds 每轮 +1 → 索引行每轮都
         * 「变了」→ 真机上增量 diff 永远命中全表 upsert（零写盘形同虚设）。
         */
        val stableRounds: Int = 0,
    ) {
        /**
         * 运行时标记（不属于序列化字段、不参与 equals，2.3.10 / 审查 四.4）：
         * `ScanIndexStore.load()` 为了避开万级目录全量解码 `files` 重列，只解轻量 meta 列，
         * 此时 [files] 是占位空列表、本标志为 true；写入 diff 时以 [fingerprint] 代证
         * 「文件集合未变」（指纹输入正是全部文件的 name:size:mtime）。回放时由
         * `ScanIndexStore.loadFiles` 按需取真实 `files` 再 copy 出正常对象。
         */
        var filesDeferred: Boolean = false
    }

    /** 子目录项：名字 + 目录 mtime（0 = 服务器不给，不可靠）。 */
    @Serializable
    data class SnapDir(val name: String, val mtime: Long)

    /**
     * 一个可回放的文件项（存该目录下所有直接文件，与实扫所见严格一致；
     * 非视频附属文件回放时仍走同一道扩展名过滤，结果与实扫等价）。
     * kind（电影/剧集）不属于文件本身，而属于「哪个根目录」，回放时由回调统一带上，所以这里不存。
     */
    @Serializable
    data class SnapFile(
        val name: String,
        val sizeBytes: Long,
        val modifiedAt: Long,
    )

    companion object {
        /**
         * 3（2.2.37 / M4）：DirSnapshot 新增 verifiedAt / stableRounds（深层目录 TTL 复查），
         * 旧快照整份作废一次走全量。2：新增 nfoFiles（P-01）。
         */
        const val VERSION = 3

        /**
         * 相邻两轮都未变化的目录最多记到多少轮。
         *
         * 取深层 TTL 回放要求的轮数（`DEEP_REPLAY_STABLE_ROUNDS = 2`）：达到即可回放，
         * 再往上累加对判定毫无意义，只会让索引行每轮变化、破坏 L3 增量写（2.3.3）。
         */
        const val MAX_STABLE_ROUNDS = 2
        private const val HEX = "0123456789abcdef"

        /** 一个文件的签名：name:size:mtime。任一变化都算不同。 */
        fun fileSignature(name: String, sizeBytes: Long, modifiedAt: Long): String =
            "$name:$sizeBytes:$modifiedAt"

        /**
         * 目录指纹：直接文件签名 + 子目录(name:mtime) → SHA-1 前 16 字节（32 hex）。
         *
         * 用摘要而不是原始拼接：大目录几百个文件，指纹串不能无限膨胀进快照。
         * 排序保证与遍历顺序无关。分隔用不可见控制字符，避免与真实文件名/目录名撞车。
         */
        fun fingerprint(fileSigs: List<String>, subDirNameMtime: List<Pair<String, Long>>): String {
            val sb = StringBuilder()
            sb.append('F')
            fileSigs.sorted().forEach { sb.append('\u0001').append(it) }
            sb.append('D')
            subDirNameMtime.sortedBy { it.first }.forEach { (n, m) -> sb.append('\u0002').append(n).append(':').append(m) }
            val digest = java.security.MessageDigest.getInstance("SHA-1")
                .digest(sb.toString().toByteArray())
            return buildString(32) {
                digest.take(16).forEach { b ->
                    val v = b.toInt() and 0xFF
                    append(HEX[v ushr 4]).append(HEX[v and 0x0F])
                }
            }
        }
    }
}
