package com.eleventv.tv.data.iptv

import android.util.Log
import com.eleventv.tv.data.store.JsonStore
import com.eleventv.tv.data.util.PerfStats
import com.eleventv.tv.data.util.runBounded
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

/**
 * 直播频道「有没有信号」的轻量探测。
 *
 * ## 为什么不能只发 HEAD
 *
 * 大量 HLS CDN（尤其国内台）对 `HEAD` 返回 405 或干脆不应答，但对 `GET` 正常。
 * 所以这里发 `GET` 并带 `Range: bytes=0-2047` —— 只要服务端支持断点（多数 HLS/HTTP
 * 源都支持），就只回前 2KB 的播放列表头，拿完立刻关连接，不会把整个 m3u8 甚至分片拉下来。
 * 不支持 Range 的源最多多读一点，也被 [READ_TIMEOUT_MS] 兜住。
 *
 * ## 判定口径
 *
 * 跟随重定向后的最终状态码落在 2xx 即视为「有信号」。刻意**不**校验响应体是不是
 * `#EXTM3U`：有的源直连 `.ts` 分片、有的是 `text/plain`、有的只在 302 跳转后才是 m3u8，
 * 校验内容会误杀大量可用台。宁可放过一个半死的源，也不要砍掉能播的台。
 *
 * ## 超时
 *
 * 探测与起播是两件事：起播可以慢慢缓冲（15s/30s），探测只需要判断「通不通」，
 * 因此用独立的短超时客户端（5s/5s），把上千台的探测总耗时压下来。
 */
object LiveProbe {

    /** 与 [com.eleventv.tv.ui.player.LivePlayerState] 一致的浏览器 UA：很多 CDN 拒裸 UA */
    private const val UA =
        "Mozilla/5.0 (Linux; Android 10; TV) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    private const val CONNECT_TIMEOUT_S = 5L
    private const val READ_TIMEOUT_S = 5L

    /**
     * 整通请求的总超时。
     *
     * readTimeout 是「两次读之间」的间隙上限，不是总时长：服务端每隔几秒才吐一个字节，
     * 单看 readTimeout 永远不会触发，一个毛病源就能把并发位占几分钟。加一条硬总时限兜住。
     */
    private const val CALL_TIMEOUT_S = 10L

    /** 专门给探测用的短超时客户端，不复用业务 [com.eleventv.tv.data.scrape.Http.client]（15s/20s 太慢） */
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_S, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_S, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_S, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(false)
            .build()
    }

    /**
     * 探测单个频道。返回 true = 有信号（最终 2xx），false = 连不上 / 非 2xx / 超时。
     *
     * 不抛异常：任何网络故障都归为 false（「没信号」正是调用方要的结论）。
     *
     * 用 `enqueue` + [suspendCancellableCoroutine] 而不是阻塞的 `execute()`：离开直播页时
     * repo 会 cancel 探测 Job，若这里阻塞住，协程只能等这通请求自己结束（最多 10s）
     * 才响应取消，期间连接与并发许可都白占着。挂上取消回调直接 `call.cancel()`，
     * socket 立刻释放，取消是真正的取消。
     */
    suspend fun isAlive(url: String): Boolean {
        if (url.isBlank()) return false
        val req = runCatching {
            Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Range", "bytes=0-2047")
                .get()
                .build()
        }.getOrElse { e ->
            // url 非法（缺 scheme、非法字符）也当「没信号」，不往上抛
            Log.d(TAG, "探测地址非法 ${url.take(60)}：${e.javaClass.simpleName}")
            return false
        }
        val call = client.newCall(req)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                // 请求已发出：主动断开，释放 socket，不等它自己超时
                runCatching { call.cancel() }
            }
            call.enqueue(object : Callback {
                override fun onFailure(c: Call, e: IOException) {
                    if (cont.isActive) cont.resume(false)
                }

                override fun onResponse(c: Call, resp: Response) {
                    // 只读状态码，不消费 body（可能是分片流）；2xx 即有信号
                    val alive = resp.code in 200..299
                    resp.close()
                    if (cont.isActive) cont.resume(alive)
                }
            })
        }
    }

    private const val TAG = "ElevenTV"
}

/**
 * 一条探测结果的缓存记录。
 *
 * [at] 是探测时间；缓存超过 TTL 后重探（源可能恢复 / 又挂掉），
 * 但 TTL 内不重复探测——否则每次进直播页都对上千台重发请求。
 */
@kotlinx.serialization.Serializable
data class ProbeEntry(
    val alive: Boolean,
    val at: Long,
)

/**
 * 批量信号探测编排：限并发 + 缓存 TTL + 增量回调。
 *
 * 探测函数 [probe] 注入（与 [IptvService] 注入 fetch 同一套路），
 * JVM 单测可以喂假探测函数，把「缓存命中不重探 / 过期重探 / 并发上限」整条逻辑钉住。
 *
 * [onResult] 会在**结果产生的那一刻**回调（不是全部跑完才回调），
 * 这样 UI 能「渐进」地把没信号的台从列表里移除，而不是干等几分钟后一次性消失。
 *
 * ## 增量落盘（2.2.34 / 性能优化规划 S4）
 *
 * 探测表可能上万条，每次整表序列化 + `fsync` 是 O(n) 的重操作：2.2.29 起按 2 秒时间窗
 * 节流，但探测几千台期间仍要反复整表重写。传入 [walFile] 后改为：
 * - 探测过程中每条结果只向 `live_probe.wal` **追加一行**（`id\tts\talive\n`，不 fsync）；
 * - 结束时（正常完成 / 取消 / 异常都走 `finally`）把日志合回内存表，**整表只写一次**
 *   `live_probe.json`，写成功后才清空日志并更新内存副本；
 * - 启动首次 [cached] 时先读整表再重放日志（进程被杀也不丢已探结果）；
 * - 追加失败（磁盘满、文件被占用）自动退回旧的「时间窗节流整表写」，探测不中断。
 *
 * `live_probe.wal` 是运行时文件：不参与备份（备份里只有 `live_probe.json`，恢复时
 * [invalidate] 会连日志一起清掉，避免旧日志污染恢复回来的表）；异常退出后下次
 * [cached] 重放它，之后任意一次成功整表写都会清掉。
 *
 * [walFile] 为 null（单测旧用例）时行为与 2.2.29 完全一致：按时间窗节流整表写。
 */
class LiveProbeService(
    private val store: JsonStore,
    /** 一次探测：返回 true = 有信号 */
    private val probe: suspend (url: String) -> Boolean,
    /** 缓存有效期：默认 6 小时 */
    private val ttlMs: Long = DEFAULT_TTL_MS,
    /** 探测期间的增量日志文件；null = 关闭增量落盘，退回整表节流写 */
    private val walFile: File? = null,
) {
    private val serializer = MapSerializer(String.serializer(), ProbeEntry.serializer())

    /**
     * 磁盘缓存的进程内副本。
     *
     * 探测表可能上万条，每次进页面 / 切栏目都从磁盘反序列化一遍是纯浪费；
     * 单实例、单写者，内存副本与磁盘内容保持一致（每次写完同步更新）。
     */
    @Volatile
    private var memo: Map<String, ProbeEntry>? = null

    /**
     * 串行化「裁剪 → 更新内存副本 → 落盘」整段（B-04）。
     *
     * 多个探测协程并发追加日志 / 触发落盘，finally 还会兜底合并写一次，并发进入时
     * 若无锁会出现「线程 A 算出较旧的快照 → 线程 B 写完较新的 → A 恢复后
     * 用旧快照覆盖内存与磁盘」的写回倒挂。增量日志流也只在持这把锁时读写。
     */
    private val persistLock = Any()

    /**
     * 运行序号（2.3.9 / 审查 P2-6 表 P2-2）：每次 [run] 开始时自增。
     *
     * 停止探测（`stopProbe`）是协作式取消，旧 Job 收尾时的 `finish(updated)` 仍可能晚于
     * 新一批 run 启动才执行；若不做归属校验，旧快照会把新一批已写入的缓存整表盖掉。
     * 只有「最近一次 run」有权写整表与更新内存副本；旧 run 追加的增量日志行由
     * 新 run 收尾时的 [applyWalFile] 一并合并，结果不丢。
     */
    private val runSeq = AtomicLong(0L)

    /** 增量日志追加流；只在持有 [persistLock] 时读写，run 结束 / invalidate 时关闭 */
    private var walOut: BufferedOutputStream? = null

    /** 读出全部缓存（不过期判断，调用方按需用 [freshCache]） */
    fun cached(): Map<String, ProbeEntry> {
        memo?.let { return it }
        synchronized(persistLock) {
            memo?.let { return it }
            val base = store.read(serializer, emptyMap())
            // 整表 + 增量日志重放（上次运行被强杀时日志还在；重放后由下次成功落盘清理）
            val merged: Map<String, ProbeEntry> = if (walFile?.exists() == true) {
                LinkedHashMap(base).also { applyWalFile(it) }
            } else {
                base
            }
            memo = merged
            return merged
        }
    }

    /**
     * 丢弃进程内副本，下次 [cached] 强制从磁盘重读。
     *
     * 备份恢复会改写 `live_probe.json`；若不清 memo，恢复回来那份探测结果
     * 会被旧副本顶住（TTL 内不重探），直播页仍按失效台移除/保留的旧逻辑跑。
     * 单写者、[memo] 是 `@Volatile`，置 null 即安全失效。
     *
     * 同时清掉增量日志：恢复回来的整表代表「此刻的真相」，恢复前残留的日志行
     * 不能重放回去顶掉它。日志清不掉只会让下次 [cached] 重放旧行，这里仍尽力删除。
     */
    fun invalidate() {
        memo = null
        synchronized(persistLock) {
            closeWalLocked()
            val file = walFile
            if (file != null && file.exists()) runCatching { file.delete() }
        }
    }

    /** 只返回 TTL 内的缓存 */
    fun freshCache(now: Long = System.currentTimeMillis()): Map<String, ProbeEntry> =
        cached().filterValues { now - it.at in 0..ttlMs }

    /**
     * 对 [channels] 中缓存过期/缺失的频道做探测，边探边通过 [onResult] 回调。
     *
     * - 缓存新鲜的结果**立即**回调（不重探），让 UI 马上拿到已知的「有/无信号」；
     * - 其余按 [concurrency] 限并发探测，每出一个结果回调一次；
     * - 探测过程中：有 [walFile] 时只追加增量日志；没有（或追加失败）时按时间窗节流整表落盘；
     * - 结束 / 取消 / 异常都兜底合并写一次。
     *
     * 本函数**不**保证不重复：同一频道并发进来两条会各探一次。调用方（repo）用
     * 单飞 Job 保证同一时刻只有一批在跑。
     */
    suspend fun run(
        channels: List<LiveChannel>,
        concurrency: Int = DEFAULT_CONCURRENCY,
        onResult: (id: String, alive: Boolean) -> Unit,
    ) {
        if (channels.isEmpty()) return
        val now = System.currentTimeMillis()
        val cache = cached()

        // 1) 新鲜的缓存直接回调，并挑出需要实际探测的
        val fresh = cache.filterValues { now - it.at in 0..ttlMs }
        val toProbe = ArrayList<LiveChannel>(channels.size)
        for (c in channels) {
            val hit = fresh[c.id]
            if (hit != null) {
                onResult(c.id, hit.alive)
            } else {
                toProbe += c
            }
        }
        // 2.4.10 审查 P3-7：所有频道都命中新鲜缓存（不探测）时不推进 runSeq——
        // 否则上一轮被取消的 run 收尾会因 owner 失配直接返回，WAL 残留且整表/memo 不更新。
        if (toProbe.isEmpty()) return
        val myRun = runSeq.incrementAndGet()

        val perfBefore = PerfStats.snapshot()
        val startedNs = System.nanoTime()

        // 2) 并发探测，结果边出边存。
        // 用固定 worker 数消费，而不是给每个频道起一个协程：上千台一次性 launch 会先排队
        // 上千个协程对象才轮到 Semaphore 限流，纯浪费内存与调度。
        val updated = java.util.concurrent.ConcurrentHashMap<String, ProbeEntry>(cache)
        val lastFlushAt = AtomicLong(0L)
        try {
            runBounded(toProbe, concurrency.coerceAtLeast(1), Dispatchers.IO) { channel ->
                val alive = probe(channel.url)
                val entry = ProbeEntry(alive, System.currentTimeMillis())
                updated[channel.id] = entry
                onResult(channel.id, alive)
                // 2.2.34（S4）：有增量日志时只追加一行（不 fsync、不整表序列化）。
                // 没有日志文件或追加失败 → 退回旧路径：按时间窗节流整表落盘。
                if (!appendWal(channel.id, entry)) {
                    val nowMs = System.currentTimeMillis()
                    val last = lastFlushAt.get()
                    if (nowMs - last >= FLUSH_INTERVAL_MS && lastFlushAt.compareAndSet(last, nowMs)) {
                        persist(updated, myRun)
                    }
                }
            }
        } finally {
            // 3) 收尾兜底：合并日志并整表写一次。正常结束写一次；被取消（离开直播页 / 切栏目）
            //    也写一次，否则最近一批已探结果会丢，下次进页面又对这批重发请求。
            finish(updated, myRun)
            val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
            PerfStats.recordTask("liveprobe", elapsedMs)
            PerfStats.logDelta("liveprobe targets=${toProbe.size} elapsedMs=$elapsedMs", perfBefore)
        }
    }

    /** 追加一条增量日志；返回 false 表示没有日志文件或写入失败，调用方应走整表落盘 */
    private fun appendWal(id: String, entry: ProbeEntry): Boolean {
        val file = walFile ?: return false
        // 频道 id 是 sha1(name|url)，正常只含十六进制字符；防御性拒绝控制字符（这类走整表写）
        if (id.isEmpty() || id.any { it == '\t' || it == '\n' || it == '\r' }) return false
        val bytes = "$id\t${entry.at}\t${if (entry.alive) "1" else "0"}\n".toByteArray(Charsets.UTF_8)
        synchronized(persistLock) {
            return try {
                val out = walOut ?: run {
                    file.parentFile?.mkdirs()
                    BufferedOutputStream(FileOutputStream(file, true)).also { walOut = it }
                }
                out.write(bytes)
                // 每次追加都 flush 到内核（不 fsync）：进程被杀也不丢已探结果，代价只是一次 write
                out.flush()
                PerfStats.add(KEY_WAL_APPENDS, 1L)
                PerfStats.add(KEY_WAL_BYTES, bytes.size.toLong())
                true
            } catch (e: Exception) {
                runCatching { Log.w(TAG, "增量日志追加失败，退回整表节流写", e) }
                closeWalLocked()
                false
            }
        }
    }

    /** 关闭追加流（只持锁调用）。flush/close 失败都不影响后续流程 */
    private fun closeWalLocked() {
        val out = walOut ?: return
        walOut = null
        runCatching { out.flush() }
        runCatching { out.close() }
    }

    /**
     * 把增量日志逐行重放到 [target]（后写覆盖先写；坏行 / 半截行忽略）。
     *
     * 行格式 `id\tts\talive\n`（alive 为 `1`/`0`）。读不到文件（不存在 / IO 错）按「无日志」处理，
     * 绝不因为日志损坏影响整表读取。
     */
    private fun applyWalFile(target: MutableMap<String, ProbeEntry>) {
        val file = walFile ?: return
        if (!file.exists()) return
        val lines = runCatching { file.readLines(Charsets.UTF_8) }.getOrNull() ?: return
        for (line in lines) {
            val parts = line.split('\t')
            if (parts.size != 3) continue
            val id = parts[0]
            if (id.isEmpty()) continue
            val at = parts[1].toLongOrNull() ?: continue
            val alive = when (parts[2]) {
                "1" -> true
                "0" -> false
                else -> continue
            }
            target[id] = ProbeEntry(alive, at)
        }
    }

    private fun clearWalLocked() {
        closeWalLocked()
        val file = walFile ?: return
        if (!file.exists()) return
        if (runCatching { file.delete() }.getOrDefault(false)) return
        // 删不掉（被占用等）就截断，绝不能留着已合并的旧行让下次启动重放回来
        runCatching { FileOutputStream(file, false).use { } }
    }

    /** 一次运行收尾：把内存表 + 日志合并后整表写一次并清日志；写失败保留日志、不更新 memo */
    private fun finish(updated: MutableMap<String, ProbeEntry>, owner: Long) {
        if (walFile == null) {
            persist(updated, owner)
            return
        }
        synchronized(persistLock) {
            // 2.3.9：已有更新的 run 接管缓存——不写整表、不动 memo；本次已追加的日志行
            // 会由新 run 收尾时 applyWalFile 合并，或下次启动重放，不会丢结果也不会盖新值
            if (owner != runSeq.get()) return
            closeWalLocked()
            // 日志里可能还有前一次失败运行遗留的行，一并合回内存表再写
            applyWalFile(updated)
            val pruned = prune(updated, System.currentTimeMillis())
            if (store.write(serializer, pruned)) {
                memo = pruned
                clearWalLocked()
            }
            // 写失败：日志保留（下次启动重放），内存副本不更新 —— 与旧 persist 语义一致
        }
    }

    /**
     * 落盘并同步内存副本；顺手裁掉超长过期项，缓存别随源更新无限膨胀。
     *
     * 只有 [JsonStore.write] 返回 true（已 fsync + rename 成功）才更新 [memo]：
     * 写盘失败时保留旧副本，磁盘与内存仍然一致，下次读取不会返回一份没落盘的数据。
     */
    private fun persist(updated: Map<String, ProbeEntry>, owner: Long) {
        synchronized(persistLock) {
            // 2.3.9：旧 run 的节流整表落盘不得覆盖新 run 的结果
            if (owner != runSeq.get()) return
            val pruned = prune(updated, System.currentTimeMillis())
            if (store.write(serializer, pruned)) {
                memo = pruned
            }
        }
    }

    /** 丢掉超过 3×TTL 都没再被探到的老记录，避免缓存文件随源更新无限变大 */
    private fun prune(map: Map<String, ProbeEntry>, now: Long): Map<String, ProbeEntry> =
        map.filterValues { now - it.at <= ttlMs * 3 }

    companion object {
        /** 默认缓存有效期 6 小时 */
        const val DEFAULT_TTL_MS = 6 * 60 * 60 * 1000L

        /**
         * 默认并发 8。
         *
         * 太高会把家用带宽打满、也容易触发源站限流；太低则上千台要探很久。
         * 8 路 × 5s 超时，最坏 1000 台 ~10 分钟探完，探测期间列表照常可用。
         */
        const val DEFAULT_CONCURRENCY = 8

        /**
         * 探测过程中两次落盘之间的最小间隔（仅在无增量日志或日志追加失败时生效）。
         *
         * 整张表（可能上万条）每次序列化都要 O(n) 并 fsync，写太勤会明显拖慢探测；
         * 结束时 finally 还会兜底写一次，中途被取消最多丢最近 2 秒内的结果。
         */
        private const val FLUSH_INTERVAL_MS = 2_000L

        /** PerfStats 计数键：增量日志追加次数与字节数（用于对比优化前后的写盘量） */
        private const val KEY_WAL_APPENDS = "liveprobe.wal.appends"
        private const val KEY_WAL_BYTES = "liveprobe.wal.bytes"

        private const val TAG = "ElevenTV"
    }
}
