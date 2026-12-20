package com.eleventv.tv.data.store

import android.util.Log
import com.eleventv.tv.data.util.PerfStats
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 极简 JSON 存储。
 *
 * ## 为什么自己写
 *
 * 全应用只有 4 个需要持久化的东西（设置、服务器列表、媒体库索引、播放记录），
 * 引 Room 要加注解处理器与 schema 迁移，收益为负。
 *
 * ## 为什么必须原子写 + fsync
 *
 * 电视会随时被拔电。直接 `writeText` 覆盖，写到一半断电就是一个截断的 JSON，
 * 下次启动反序列化失败 → 服务器配置与播放记录全丢。因此先写 `.tmp` 再 rename：
 * rename 在同一分区上是原子的，要么是旧文件、要么是新文件，不存在中间态。
 *
 * **但 rename 的原子性只对目录项（元数据）成立**：`writeText` 关闭流只是把数据交给
 * 内核页缓存，此时 rename 先落盘、数据块后落盘是完全可能的。结果就是 rename 成功
 * 但文件是 0 字节——比截断更糟，因为长度合法、看起来「读到了空数组」。
 * 所以写完之后必须 `fd.sync()` 把数据真正刷到块设备，再 rename。
 *
 * @param openRead 读取实现的注入点，**只为单测**能构造「读盘抛异常」的场景
 *   （P0-2 的回归用例：读失败不能把主文件当损坏挪走）。默认就是 `file.readText()`，
 *   生产路径的行为与之前完全一致——这一点由「默认值不改变任何语义」保证，
 *   不需要调用方配合改任何一行。
 */
class JsonStore(
    private val file: File,
    /**
     * 流式读取的输入流注入点（2.3.9 / 审查 P2-6 表 P2-4），**只为单测**能模拟读盘抛异常；
     * 默认就是普通文件输入流。见 [readStream]。
     *
     * 注意顺序：必须放在 [openRead] 之前——原构造是 `JsonStore(file) { ... }` 的尾随
     * lambda 写法绑定最后一个参数，把新参数排到末尾会悄悄把现有调用方（`openRead` 注入）
     * 变成注入 `openStream`，破坏既有单测/语义。
     */
    private val openStream: (File) -> InputStream = { it.inputStream() },
    private val openRead: (File) -> String = { it.readText() },
) {

    /** 数据文件路径（内部用：IptvService 从旧整表文件推目录、指纹与导出快照） */
    internal val path: File get() = file

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val lock = Any()

    fun <T> read(deserializer: DeserializationStrategy<T>, fallback: T): T = synchronized(lock) {
        if (!file.exists()) return fallback
        // 「读失败」和「读到了坏内容」必须分成两条路（2.2.9 修复 P0-2）。
        //
        // 以前是一句 `runCatching { file.readText() }.getOrNull()`，IO 异常和空内容
        // 落到同一个 null 上，接着就 `quarantine()` —— 那是 `renameTo`，会把这个
        // **唯一的好文件**挪走，再用可能几小时前的 `.bak` 顶上去并原子回写主文件。
        // 于是一次瞬时 IO 错误（存储抖动、EBUSY、外置存储掉线、内存吃紧导致 OOM）
        // 就等于「服务器配置 / 播放记录 / 刮削结果静默回退到上次备份」，
        // 用户只看到「库变小了」。这是这份代码里后果最重的一处。
        //
        // 现在：读失败只返回 fallback，**一个字节都不动磁盘**，等下次读成功即可。
        // 只有「确实读到了、但内容为空或解析不了」才算损坏——那才是真的没救了。
        val text = try {
            openRead(file)
        } catch (e: Exception) {
            // 日志本身用 runCatching 包住：留痕是次要的，「保住用户文件、本次用回退值」
            // 才是这段代码的唯一职责，不该因为日志失败（比如 JVM 单测里 android.util.Log
            // 是个会抛异常的桩）而把异常再抛给上层、让调用方以为数据没了。
            runCatching { Log.w(TAG, "读取 ${file.name} 失败，保留原文件、本次使用回退值", e) }
            return fallback
        }
        // 空文件几乎没有可能是「合法的空数据」：写入路径永远是「先写 tmp 再整份 rename」，
        // 真正的空数据也会被序列化成 `[]`。所以 0 字节一律按损坏处理。
        if (text.isBlank()) {
            quarantine("文件为空（疑似断电截断）")
            return restoreFromBackup(deserializer) ?: fallback
        }
        runCatching { json.decodeFromString(deserializer, text) }
            .getOrElse { e ->
                quarantine(e.message ?: "反序列化失败")
                restoreFromBackup(deserializer) ?: fallback
            }
    }

    /**
     * 流式读取 JSON（2.3.9 / 审查 P2-6 表 P2-4）：不把整个文件读成 String 再解析。
     *
     * 旧 [read] 用 `file.readText()`：`UTF-8 字节 → String → 解码对象` 三份同时在堆上，
     * 大的缓存文件（EPG 节目单可达数 MB）冷启动 / 刷新时会拉高峰值内存。这里直接
     * `decodeFromStream`，解析器分块读入，只有解码后的对象常驻。
     *
     * 错误语义与 [read] 完全一致：
     * - 文件不存在 → fallback；
     * - 打开/读流 IO 失败 → 只返回 fallback，**一个字节都不动磁盘**，下次读成功即可；
     * - 空白文件 / 解析失败 → 按损坏隔离（挪成 .corrupt），尝试用 `.bak` 恢复；
     * - 其余 → 返回解码结果。
     */
    @OptIn(ExperimentalSerializationApi::class)
    fun <T> readStream(
        deserializer: DeserializationStrategy<T>,
        fallback: T,
    ): T = synchronized(lock) {
        if (!file.exists()) return fallback
        // 2.4.4（审查 #8）：单次开流完成「空白检测 + 流式解析」。先扫前导空白：
        // - 读到 EOF 说明是空白文件（按损坏隔离）；
        // - 读到首个非空白字节后，把它（以及非 JSON 空白的控制字符）放进前缀缓冲，
        //   与剩余流拼成 SequenceInputStream 交给 decodeFromStream。
        // 旧实现为检测空白先开一次流、关掉再开一次，冷启动多一次 open/close。
        val input = try {
            openStream(file)
        } catch (e: Exception) {
            runCatching { Log.w(TAG, "读取 ${file.name} 失败，保留原文件、本次使用回退值", e) }
            return fallback
        }
        var blank = false
        var result: Result<T>? = null
        try {
            input.use { raw ->
                val buffered = if (raw is BufferedInputStream) raw else BufferedInputStream(raw, READ_BUFFER_BYTES)
                val prefix = ByteArrayOutputStream(4)
                while (true) {
                    val b = buffered.read()
                    if (b < 0) {
                        blank = true
                        break
                    }
                    if (b > 0x20) {
                        prefix.write(b)
                        break
                    }
                    // 只丢 JSON 合法空白（空格/TAB/LF/CR）；其它 <=0x20 控制字符保留给解析器按坏内容处理
                    if (b != 0x20 && b != 0x09 && b != 0x0A && b != 0x0D) prefix.write(b)
                }
                if (!blank) {
                    val replay = SequenceInputStream(ByteArrayInputStream(prefix.toByteArray()), buffered)
                    result = try {
                        Result.success(json.decodeFromStream(deserializer, replay))
                    } catch (e: java.io.IOException) {
                        throw e
                    } catch (e: Exception) {
                        Result.failure(e)
                    }
                }
            }
        } catch (e: java.io.IOException) {
            // 读流中途 IO 异常：不能把主文件当损坏挪走（同 read 的 P0-2 语义）
            runCatching { Log.w(TAG, "读取 ${file.name} 中断，保留原文件、本次使用回退值", e) }
            return fallback
        }
        if (blank) {
            quarantine("文件为空（疑似断电截断）")
            return restoreFromBackup(deserializer) ?: fallback
        }
        val decoded = result
        if (decoded != null && decoded.isSuccess) return decoded.getOrThrow()
        val error = decoded?.exceptionOrNull()
        quarantine(error?.message ?: "反序列化失败")
        restoreFromBackup(deserializer) ?: fallback
    }

    /**
     * 另存一份 `.bak`。
     *
     * 只在「整库重建」这种不可逆的时刻调用（扫描完成后覆盖 library.json），
     * 平时刮削每 5 条写一次盘，每次都拷贝一份几百 KB 的 JSON 不值得。
     * 有了它，主文件被写坏时还能把上一次的库捞回来——否则用户看到的就是
     * 「媒体库是空的」，且所有海报与刮削结果一起没了。
     */
    fun backup(): Boolean = synchronized(lock) {
        if (!file.exists()) return false
        val bak = File(file.parentFile, "$BACKUP_SUFFIX")
        // P1-6：备份也必须是「写临时文件 → fsync → 原子替换」。旧实现直接 copyTo 覆盖
        // 目标：拷贝中途断电会把 .bak 截断；此后主文件一旦损坏，restoreFromBackup 读不出
        // 这份「唯一备份」，直接回退到空数据。与主文件写入走同一套原子替换逻辑。
        val tmp = File(file.parentFile, "$BACKUP_SUFFIX.tmp")
        val ok = runCatching {
            file.inputStream().use { input ->
                FileOutputStream(tmp).use { out ->
                    input.copyTo(out, COPY_BUFFER_BYTES)
                    out.flush()
                    out.fd.sync()
                }
            }
            replace(tmp, bak)
        }.getOrElse { e ->
            runCatching { Log.w(TAG, "备份 ${file.name} 失败", e) }
            false
        }
        if (!ok) runCatching { if (tmp.exists()) tmp.delete() }
        ok
    }

    /** 主文件坏了：用备份顶上，并把它写回主文件，避免下次再走这条路（2.4.4 流式解析备份） */
    @OptIn(ExperimentalSerializationApi::class)
    private fun <T> restoreFromBackup(deserializer: DeserializationStrategy<T>): T? {
        val bak = File(file.parentFile, "$BACKUP_SUFFIX")
        if (!bak.exists()) return null
        if (bak.length() == 0L) return null
        val value = runCatching {
            openStream(bak).use { raw ->
                val buffered = if (raw is BufferedInputStream) raw else BufferedInputStream(raw, READ_BUFFER_BYTES)
                json.decodeFromStream(deserializer, buffered)
            }
        }.getOrNull()
        if (value == null) {
            logW("${bak.name} 也读不出来，只能从空数据开始")
            return null
        }
        logW("${file.name} 已从 ${bak.name} 恢复")
        // 回写必须走 write()：只有它带 tmp + fd.sync() + ATOMIC_MOVE。
        // 原来的 bak.copyTo(file) 是普通覆盖，而此刻 quarantine 已经把损坏的主文件挪走，
        // 磁盘上唯一的新主文件就是这个非原子写入 —— 恢复过程中再断一次电就得到半截 JSON，
        // 下次启动又要重走一遍损坏流程。
        // read() 与 write() 持有同一把可重入锁，这里直接调用不会死锁。
        @Suppress("UNCHECKED_CAST")
        val serializer = deserializer as? SerializationStrategy<T>
        if (serializer == null) {
            logW("${file.name} 的反序列化器不支持序列化，跳过原子回写")
        } else if (!write(serializer, value)) {
            logW("${file.name} 回写失败，下次启动仍会走恢复流程")
        }
        return value
    }

    /** 备份文件名：`library.json` → `library.json.bak` */
    private val BACKUP_SUFFIX: String get() = "${file.name}.bak"

    /**
     * 把损坏的文件挪走留证。
     *
     * 备份名带时间戳而不是固定 `.corrupt`：固定名在第二次损坏时会覆盖第一次的证据，
     * 而「连续两次损坏」恰恰是最需要看现场的情况。
     *
     * 2.2.9：只保留最近 [CORRUPT_KEEP] 份。文件名形如
     * `library.json.20261214-061500.corrupt`，时间戳格式是定长的 `yyyyMMdd-HHmmss`，
     * 所以**按名字倒序就等于按时间倒序**，不必解析时间（解析失败的老文件也能被排到后面）。
     * 之前是只增不减：每次损坏留一份，用户库里几 MB 的 JSON 攒上几十份，
     * 在 8GB 的电视盒子上是实打实的空间泄漏——而这些老现场早没人看了。
     */
    private fun quarantine(reason: String) {
        val stamp = runCatching {
            SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        }.getOrDefault(System.currentTimeMillis().toString())
        val backup = File(file.parentFile, "${file.name}.$stamp.corrupt")
        val moved = runCatching { file.renameTo(backup) }.getOrDefault(false)
        logW("${file.name} 已损坏（$reason），备份到 ${backup.name}：$moved")
        pruneCorrupt()
    }

    /**
     * 记日志失败不能影响主流程：JVM 单测里 android.util.Log 是抛异常的桩（与 Http.logW 同因）。
     * 之前恢复/隔离路径里的 Log.w 是裸调用，单测一走到损坏恢复就会抛 RuntimeException。
     */
    private fun logW(msg: String) {
        runCatching { Log.w(TAG, msg) }
    }

    /** 只留最近 [CORRUPT_KEEP] 份 `.corrupt`，其余删掉。失败静默——清理不该影响主流程 */
    private fun pruneCorrupt() {
        val dir = file.parentFile ?: return
        runCatching {
            val prefix = "${file.name}."
            val olds = dir.listFiles { f ->
                f != null && f.isFile && f.name.startsWith(prefix) && f.name.endsWith(CORRUPT_SUFFIX)
            }?.sortedByDescending { it.name }.orEmpty()
            olds.drop(CORRUPT_KEEP).forEach { it.delete() }
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    fun <T> write(serializer: SerializationStrategy<T>, value: T): Boolean = synchronized(lock) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        val startedNs = System.nanoTime()
        var written = 0L
        val ok = runCatching {
            // 流式编码（2.2.30 / 性能路线图 S2）：不再 encodeToString() 出整份 String
            // 再 toByteArray() 复制第二份；直接编码进 .tmp 的缓冲流，写完 flush + fsync。
            // 输出字节与旧实现完全一致（UTF-8 JSON），由 JsonStoreTest 逐字节钉住。
            FileOutputStream(tmp).use { out ->
                val buffered = BufferedOutputStream(out, WRITE_BUFFER_BYTES)
                json.encodeToStream(serializer, value, buffered)
                buffered.flush()
                out.fd.sync()          // 关键：缓冲层先刷出，数据再于 rename 前落到块设备
                written = tmp.length()
            }
            replace(tmp, file)
        }.getOrElse { e ->
            runCatching { Log.w(TAG, "写入 ${file.name} 失败", e) }
            false
        }
        if (ok) {
            PerfStats.recordWrite(written, (System.nanoTime() - startedNs) / 1_000_000L)
        } else {
            PerfStats.recordWriteFailure()
            // 失败时清掉半截 .tmp，别在数据目录里留垃圾（旧文件保持不变）
            runCatching { if (tmp.exists()) tmp.delete() }
            runCatching { Log.w(TAG, "写入 ${file.name} 未成功，旧文件保持不变") }
        }
        ok
    }

    /**
     * 用 tmp 覆盖目标文件。
     *
     * 优先 `ATOMIC_MOVE`（一步替换目录项，中间不存在「文件不存在」的窗口）；
     * 部分外挂存储不支持原子移动，退回旧的两步写法。
     */
    private fun replace(tmp: File, target: File): Boolean {
        val atomic = runCatching {
            Files.move(
                tmp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
            true
        }.getOrDefault(false)
        if (atomic) return true

        val renamed = runCatching { tmp.renameTo(target) }.getOrDefault(false)
        if (renamed) return true
        // 最后兜底：delete + rename 之间存在「文件不存在」窗口（审查 2.2.27 要求
        // 确认删除目标后 rename 仍失败时有可靠副本）。先把旧目标复制成恢复副本，
        // 新文件替换成功才删；替换仍失败就把恢复副本写回目标。
        val recovery = File(target.parentFile, target.name + RECOVERY_SUFFIX)
        return runCatching {
            val hadTarget = target.exists()
            if (hadTarget) {
                target.copyTo(recovery, overwrite = true)
                if (!recovery.exists()) return@runCatching false
            }
            if (hadTarget && !target.delete()) return@runCatching false
            if (tmp.renameTo(target)) {
                recovery.delete()
                true
            } else {
                if (hadTarget) {
                    runCatching { recovery.copyTo(target, overwrite = true) }
                }
                recovery.delete()
                false
            }
        }.getOrDefault(false).also { ok ->
            if (!ok) runCatching { recovery.delete() }
        }
    }

    /**
     * 删除主文件。
     *
     * 2.2.9：连 `.bak` 一起删。只删主文件会留下一个孤儿备份，下次 [read] 发现主文件
     * 不存在就直接返回 fallback，但 `backup()` 的 `.bak` 还在磁盘上——它既不会被用上，
     * 也不会被清掉。用户执行「清空数据」后，那份旧库的完整副本还躺在私有目录里。
     */
    fun delete() = synchronized(lock) {
        runCatching { file.delete() }
        runCatching { File(file.parentFile, BACKUP_SUFFIX).delete() }
    }

    private companion object {
        const val TAG = "ElevenTV"

        /** `.corrupt` 现场文件保留份数：够定位「连续两次损坏」，又不至于把存储吃满 */
        const val CORRUPT_KEEP = 3
        const val CORRUPT_SUFFIX = ".corrupt"

        /** 降级替换时保存旧目标的恢复副本后缀 */
        const val RECOVERY_SUFFIX = ".replace-recovery"

        /** 流式写盘的缓冲区大小：32KB 够摊平系统调用，又不至于在大库上占内存 */
        const val WRITE_BUFFER_BYTES = 32 * 1024

        /** 备份拷贝缓冲区（与写盘一致） */
        const val COPY_BUFFER_BYTES = 32 * 1024

        /** 流式读取缓冲区（2.3.9）：减少小 byte 读取次数，又不额外驻留整份内容 */
        const val READ_BUFFER_BYTES = 64 * 1024
    }
}
