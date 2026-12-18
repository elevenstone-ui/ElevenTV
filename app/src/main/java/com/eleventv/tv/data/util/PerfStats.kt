package com.eleventv.tv.data.util

import android.util.Log
import com.eleventv.tv.BuildConfig
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 轻量性能计数器（2.2.30 / 性能路线图 Phase 0 基线）。
 *
 * 只累加次数/字节/耗时，不在每个事件上打日志、不碰 UI。任务结束时用 [logDelta]
 * 把「任务开始以来的增量」打一行 logcat（仅 Debug 构建；Release 直接返回，不拼字符串），
 * 便于用 `adb logcat -s ElevenTV-Perf` 对比优化前后的写盘次数、写字节与任务耗时。
 *
 * 刻意不做采样/上报/持久化：进程内计数器，重启归零，零额外 IO。
 */
object PerfStats {
    private const val TAG = "ElevenTV-Perf"

    const val KEY_WRITE_COUNT = "json.write.count"
    const val KEY_WRITE_BYTES = "json.write.bytes"
    const val KEY_WRITE_MS = "json.write.ms"
    const val KEY_WRITE_FAIL = "json.write.fail"

    private val counters = ConcurrentHashMap<String, AtomicLong>()

    fun add(key: String, delta: Long) {
        counters.getOrPut(key) { AtomicLong(0L) }.addAndGet(delta)
    }

    fun count(key: String): Long = counters[key]?.get() ?: 0L

    /** 记录一次 JsonStore 成功落盘：写入字节与耗时（含序列化、fsync、rename） */
    fun recordWrite(bytes: Long, durationMs: Long) {
        add(KEY_WRITE_COUNT, 1L)
        add(KEY_WRITE_BYTES, bytes)
        add(KEY_WRITE_MS, durationMs)
    }

    fun recordWriteFailure() {
        add(KEY_WRITE_FAIL, 1L)
    }

    /** 记录一次高层任务耗时（如 scrape / scan），累计到 `<name>.runs` 与 `<name>.ms` */
    fun recordTask(name: String, durationMs: Long) {
        add("$name.runs", 1L)
        add("$name.ms", durationMs)
    }

    /** 当前全部计数器的快照，用于计算任务前后的增量 */
    fun snapshot(): Map<String, Long> = counters.mapValues { it.value.get() }

    /**
     * 生成 [before] → [after]（默认当前快照）的增量描述；无变化的键不出现。
     *
     * 纯字符串计算，便于单测钉住格式；日志输出由 [logDelta] 负责。
     */
    fun delta(before: Map<String, Long>, after: Map<String, Long> = snapshot()): String {
        val keys = (before.keys + after.keys).sorted()
        return keys.mapNotNull { key ->
            val d = (after[key] ?: 0L) - (before[key] ?: 0L)
            if (d == 0L) null else "$key=$d"
        }.joinToString(", ")
    }

    /** Debug 构建把 [before] 之后的计数增量打到 logcat；Release 直接返回 */
    fun logDelta(label: String, before: Map<String, Long>) {
        if (!BuildConfig.DEBUG) return
        runCatching {
            val d = delta(before)
            Log.i(TAG, "$label ${if (d.isEmpty()) "(no change)" else d}")
        }
    }

    /** 仅单测使用：清空全部计数器 */
    fun reset() {
        counters.clear()
    }
}
