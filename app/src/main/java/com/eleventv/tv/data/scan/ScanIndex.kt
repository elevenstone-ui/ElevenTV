package com.eleventv.tv.data.scan

/**
 * L3 增量目录树索引的纯逻辑（2.3.1）。
 *
 * 这一版把「扫描快照」从 `scan_snapshot.json` 整表 JSON 写，升级为 SQLite 按目录增量写：
 * 每个 dirKey 一行（[ScanSnapshot.DirSnapshot] 的 JSON），元信息（version/settingsSig/
 * 上次全检时间）单独存。本文件只放**不依赖 Android、可 JVM 单测**的判定逻辑：
 * - [diffScanDirs] / [dirSnapshotChanged]：新旧目录树的最小变更集（写盘从整表 O(N) 降为增量 O(Δ)）；
 *   2.3.3 起 `stableRounds` 封顶 2、`verifiedAt` 纯刷新按 12h 阈值合并，否则真机每轮
 *   元数据刷新会把增量写拖回全表 upsert；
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
 * `verifiedAt` 纯刷新落盘的最小间隔（2.3.3 / L3 写放大治理）：12 小时。
 *
 * 每次扫描都会把「本轮完整校验」的目录 `verifiedAt` 刷成当前时间（无法避免——它代表
 * 新鲜度）；若把它当内容变化每轮落盘，真机上每轮仍是全表 upsert（实测 608/608 行全变）。
 * 新鲜度只需保证「不超过 M4 深层 TTL(24h)」，取一半 12h 合并写入：12h 内的重复扫描零写盘，
 * 跨过阈值的那一轮统一刷新一次。内容、稳定轮次、时钟回拨则立即写，绝不被合并。
 */
internal const val VERIFIED_AT_REFRESH_INTERVAL_MS = 12L * 60 * 60 * 1000

/**
 * 单个目录快照的变化判定（2.3.3 起不再是整对象 equals）。
 *
 * 立即视为变化的字段（回放内容 / 回放前提）：
 * - fingerprint / files / subDirs / nfoFiles：可回放内容变了，必须写；
 * - stableRounds：只在 0→1→2 封顶前的头两轮变化（见 `MAX_STABLE_ROUNDS`），
 *   是深层 TTL 回放的前提，必须落盘；
 * - verifiedAt：仅当「时钟回拨」（新值小于旧值，需立刻覆盖未来时间避免阻塞 TTL）或
 *   距上次落盘刷新已跨过 [refreshIntervalMs] 时才写；阈值内的纯刷新合并跳过。
 */
internal fun dirSnapshotChanged(
    old: ScanSnapshot.DirSnapshot,
    new: ScanSnapshot.DirSnapshot,
    refreshIntervalMs: Long = VERIFIED_AT_REFRESH_INTERVAL_MS,
): Boolean {
    if (old.fingerprint != new.fingerprint) return true
    // 2.3.10（审查 四.4 / F-30）：懒加载基线的 files 列尚未解码（filesDeferred=true），
    // 指纹相等即已证明文件集合的 name/size/mtime 一致，不必比占位空列表；
    // 普通内存快照（含单测构造的完整对象）仍逐字段比较。
    if (!old.filesDeferred && old.files != new.files) return true
    if (old.subDirs != new.subDirs) return true
    if (old.nfoFiles != new.nfoFiles) return true
    if (old.stableRounds != new.stableRounds) return true
    if (old.verifiedAt == new.verifiedAt) return false
    if (old.verifiedAt <= 0L) return true          // 旧行没有新鲜度基线（0=从未校验）→ 立刻落盘
    if (new.verifiedAt < old.verifiedAt) return true  // 时钟回拨：立刻覆盖未来的旧值
    return new.verifiedAt - old.verifiedAt >= refreshIntervalMs
}

/**
 * 计算从旧目录树 [old] 到新目录树 [new] 的最小变更集。
 *
 * - [old] 为 null（首次扫描 / 快照作废重建）→ 全量 upsert，无删除；
 * - 新增或变化的 dirKey → upsert，判定见 [dirSnapshotChanged]（内容/stableRounds 立即写，
 *   verifiedAt 纯刷新按 [refreshIntervalMs] 合并）；
 * - 旧树里有、新树里没有的 dirKey → delete（目录被删或不再扫描）；
 * - 未变的目录 → 不写（无变更扫描零写盘）。
 *
 * 结果顺序稳定：upserts 按 [new] 的迭代顺序，deletes 按 [old] 的迭代顺序，便于单测与复现。
 */
internal fun diffScanDirs(
    old: Map<String, ScanSnapshot.DirSnapshot>?,
    new: Map<String, ScanSnapshot.DirSnapshot>,
    refreshIntervalMs: Long = VERIFIED_AT_REFRESH_INTERVAL_MS,
): ScanDirChange {
    if (old == null) return ScanDirChange(new.toList(), emptyList())
    val upserts = ArrayList<Pair<String, ScanSnapshot.DirSnapshot>>()
    for ((key, value) in new) {
        val prev = old[key]
        if (prev == null || dirSnapshotChanged(prev, value, refreshIntervalMs)) upserts += key to value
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
