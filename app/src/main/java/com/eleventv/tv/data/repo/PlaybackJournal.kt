package com.eleventv.tv.data.repo

import com.eleventv.tv.data.model.PlaybackRecord
import com.eleventv.tv.data.util.PerfStats
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream

/**
 * 播放进度的增量日志（2.3.9 / 审查 P2-6 表 P2-5）。
 *
 * ## 背景
 *
 * 播放中每 15 秒由 [com.eleventv.tv.ui.player.PlayerState] 的 ticker 调一次落盘；
 * 旧实现每次都把整份 `playback.json`（播放记录上百条时几百 KB）序列化、写临时文件、
 * `fsync`、原子 rename。15 秒一次的全表重写 + fsync 对电视盒子的 eMMC 是持续的写放大。
 *
 * ## 做法（与 S4 的 live_probe.wal 同构）
 *
 * - 播放中的周期兜底（durable = false）只往 `playback.wal` 追加一行「这一条记录的最新
 *   JSON」并 flush 到内核（**不 fsync**）：单次只是一百多字节的 write，意外断电仍最多
 *   丢 15 秒进度，语义不回归；
 * - 暂停 / 退出 / 播完 / 换集等关键点（durable = true）以及删除服务器、备份导出等
 *   破坏性/低频操作仍整表写 `playback.json`，成功后清空增量日志；
 * - 启动时先读 `playback.json`，再把增量日志逐行重放上去（后写覆盖先写，坏行忽略）。
 *
 * 行格式：一行一个 [PlaybackRecord] 的 JSON（JSON 会把换行转义成 `\n`，天然单行），
 * 用 `\n` 分隔。重放顺序与 [playbackWithProgress] 一致：同 entryId 的记录先移除再追加到末尾。
 */
internal object PlaybackWal {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    fun encode(record: PlaybackRecord): String =
        json.encodeToString(PlaybackRecord.serializer(), record)

    fun decode(line: String): PlaybackRecord? = runCatching {
        json.decodeFromString(PlaybackRecord.serializer(), line)
    }.getOrNull()

    /**
     * 把增量日志行重放到 [base] 之上。
     *
     * 空行 / 半截行 / 解析失败的行一律跳过（绝不影响整表读取）；同一 entryId 后写覆盖先写，
     * 且与 [playbackWithProgress] 一样移到列表末尾。
     *
     * 2.4.4（审查 #5）：用 LinkedHashMap 承接 base，重放时 remove + put 即保持「移除旧位并
     * 追加末尾」的语义，复杂度从 O(L × N) 降到 O(L + N)；支持 Sequence 供文件流式逐行读取。
     */
    fun replay(base: List<PlaybackRecord>, lines: Sequence<String>): List<PlaybackRecord> {
        val merged = LinkedHashMap<String, PlaybackRecord>(base.size * 2 + 16)
        for (record in base) merged[record.entryId] = record
        for (line in lines) {
            if (line.isBlank()) continue
            val record = decode(line.trim()) ?: continue
            merged.remove(record.entryId)
            merged[record.entryId] = record
        }
        return merged.values.toList()
    }

    /** 列表版本（单测与内存调用方）；语义同 Sequence 重载。 */
    fun replay(base: List<PlaybackRecord>, lines: List<String>): List<PlaybackRecord> =
        replay(base, lines.asSequence())
}

/**
 * `playback.wal` 文件包装：追加 / 加载重放 / 清空。调用方负责加锁。
 *
 * 从 [LocalRepository] 抽出来是为了能在 JVM 单测里直接用临时文件钉住
 * 「追加→重放→清空→坏行忽略」的行为，不必起 Android 环境。
 */
internal class PlaybackJournal(private val file: File) {

    /** 追加一条记录（不 fsync）。返回 false 表示写失败，调用方应回退整表落盘。 */
    fun append(record: PlaybackRecord): Boolean {
        val line = PlaybackWal.encode(record) + "\n"
        val bytes = line.toByteArray(Charsets.UTF_8)
        return try {
            file.parentFile?.mkdirs()
            // 2.4.10 审查 P3-5：断电可能留下无换行结尾的半截 JSON；新追加前若末字节不是 '\n'
            // 先补一个换行，否则新记录会粘在坏行尾部被一起当成坏行跳过（丢断电后第一条进度）。
            val needsNewline = file.isFile && file.length() > 0 && !endsWithNewline(file)
            FileOutputStream(file, true).use { out ->
                if (needsNewline) out.write('\n'.code)
                out.write(bytes)
                out.flush()
            }
            PerfStats.add(KEY_APPENDS, 1L)
            PerfStats.add(KEY_BYTES, bytes.size.toLong())
            true
        } catch (_: Exception) {
            false
        }
    }

    /** 文件末字节是否为换行（空文件/读失败按需要补换行处理由调用方判断长度） */
    private fun endsWithNewline(f: File): Boolean = try {
        java.io.RandomAccessFile(f, "r").use { raf ->
            raf.seek(raf.length() - 1)
            raf.read() == '\n'.code
        }
    } catch (_: Exception) {
        true
    }

    /** 读取增量日志并重放到 [base] 之上；文件不存在 / 读取失败按无日志处理（2.4.4 逐行流式读）。 */
    fun load(base: List<PlaybackRecord>): List<PlaybackRecord> {
        if (!file.isFile) return base
        return try {
            file.bufferedReader(Charsets.UTF_8).use { reader ->
                PlaybackWal.replay(base, reader.lineSequence())
            }
        } catch (_: Exception) {
            base
        }
    }

    /** 清空增量日志（整表落盘成功后调用）。删不掉就截断，绝不能留旧行重放。 */
    fun clear(): Boolean {
        if (!file.exists()) return true
        if (runCatching { file.delete() }.getOrDefault(false)) return true
        return runCatching { FileOutputStream(file, false).use { } }.isSuccess
    }

    /** 是否有待合并的增量日志（测试/诊断用） */
    fun pendingBytes(): Long = if (file.isFile) file.length() else 0L

    private companion object {
        const val KEY_APPENDS = "playback.wal.appends"
        const val KEY_BYTES = "playback.wal.bytes"
    }
}
