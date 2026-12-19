package com.eleventv.tv.data.scan

/**
 * L3 增量目录树索引的纯逻辑（2.3.1）。
 *
 * 这一版把「扫描快照」从 `scan_snapshot.json` 整表 JSON 写，升级为 SQLite 按目录增量写：
 * 每个 dirKey 一行（[ScanSnapshot.DirSnapshot] 的 JSON），元信息（version/settingsSig/
 * 上次全检时间）单独存。本文件只放**不依赖 Android、可 JVM 单测**的判定逻辑：
 * - [diffScanDirs]：新旧目录树的最小变更集（写盘从整表 O(N) 降为增量 O(Δ)）；
 * - [needsPeriodicFullCheck]：定期全检调度（漏扫兜底，配合 M4 的深层 TTL）。
 *
 * 之所以单独拆出纯函数：Android SQLite 在 JVM 单测里是抛异常的桩，把「差哪些目录、
 * 该不该全检」这类判定做成纯逻辑，就能用假实现把整条编排钉死（与 L1 的
 * `LibraryStore` + `LibraryPersistence` 同款模式）。
 */

/**
 * 目录级增量变更集：只写变化的目录。
 *
 * [upserts] 是 (dirKey → 该目录快照)，[deletes] 是消失的 dirKey。
 * [isEmpty] 为 true 时本轮不写盘——这是「无变更扫描零写盘」的关键。
 */
internal data class ScanDirChange(
    val upserts: List<Pair<String, ScanSnapshot.DirSnapshot>>,
    val deletes: List<String>,
) {
    val isEmpty: Boolean get() = upserts.isEmpty() && deletes.isEmpty()
}

/**
 * 计算从旧目录树 [old] 到新目录树 [new] 的最小变更集。
 *
 * - [old] 为 null（首次扫描 / 快照作废重建）→ 全量 upsert，无删除；
 * - 新增或内容变化的 dirKey → upsert。比较用 [ScanSnapshot.DirSnapshot] 的 data class
 *   equals，覆盖 fingerprint/files/subDirs/nfoFiles/verifiedAt/stableRounds 全部字段：
 *   任一字段变化都说明这层的可回放内容变了，必须刷新落盘；
 * - 旧树里有、新树里没有的 dirKey → delete（目录被删或不再扫描）；
 * - 完全相同的目录 → 不写。
 *
 * 结果顺序稳定：upserts 按 [new] 的迭代顺序，deletes 按 [old] 的迭代顺序，便于单测与复现。
 */
internal fun diffScanDirs(
    old: Map<String, ScanSnapshot.DirSnapshot>?,
    new: Map<String, ScanSnapshot.DirSnapshot>,
): ScanDirChange {
    if (old == null) return ScanDirChange(new.toList(), emptyList())
    val upserts = ArrayList<Pair<String, ScanSnapshot.DirSnapshot>>()
    for ((key, value) in new) {
        if (old[key] != value) upserts += key to value
    }
    val deletes = ArrayList<String>()
    for (key in old.keys) {
        if (key !in new) deletes += key
    }
    return ScanDirChange(upserts, deletes)
}

/**
 * 定期全检周期（2.3.1 / L3）：7 天。
 *
 * 比 M4 的 24h 深层 TTL 长得多：TTL 负责「-level 内稳定就跳过 list」，
 * 全检负责「无论如何每隔一段时间真正完整校验一次」，防止个别 NAS 的 mtime
 * 不可靠导致长期漏扫（L3 规划里的「定期全检调度」与「漏扫检测」）。
 */
internal const val PERIODIC_FULL_CHECK_INTERVAL_MS = 7L * 24 * 60 * 60 * 1000

/**
 * 是否需要强制全量重扫。
 *
 * - [lastFullCheckAt] <= 0（库建立以来从未全检 / 记录丢失）→ true；
 * - 时钟回拨（记录时间落在未来）→ 按需要处理，true；
 * - 距上次全检超过 [intervalMs] → true；
 * - 否则 false。
 *
 * 纯函数：时间判断与状态读取解耦，单测可直接钉住边界（正好等于周期不算过期）。
 */
internal fun needsPeriodicFullCheck(
    lastFullCheckAt: Long,
    nowMs: Long,
    intervalMs: Long = PERIODIC_FULL_CHECK_INTERVAL_MS,
): Boolean {
    if (lastFullCheckAt <= 0L || lastFullCheckAt > nowMs) return true
    return nowMs - lastFullCheckAt > intervalMs
}
