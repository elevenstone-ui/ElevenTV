package com.eleventv.tv.data.player

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DataSourceException
import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.data.model.TextId
import com.eleventv.tv.data.model.text
import com.eleventv.tv.data.smb.SmbException
import com.eleventv.tv.data.smb.SmbFile
import com.eleventv.tv.data.smb.SmbPool
import com.eleventv.tv.R
import java.io.IOException

/**
 * 本次播放的 SMB 读取统计。
 *
 * 播放「一直转圈不出画面」有两大类完全不同的原因，光看界面分不出来：
 * - `bytesRead == 0` → 一个字节都没拿到，是取流问题（连接/权限/超时）；
 * - `bytesRead` 很大却仍不出画面 → 数据到了，是解封装/解码问题。
 * 把这两个数字显示/记录出来，才不用靠猜。
 */
object SmbIoStats {

    @Volatile var bytesRead = 0L
    @Volatile var readCalls = 0
    @Volatile var openCalls = 0
    @Volatile var openCostMs = 0L
    @Volatile var firstReadCostMs = -1L

    /** 本次播放里「连接断了又接回来」的次数：>0 说明网络/NAS 不稳，但播放已被兜住 */
    @Volatile var reconnects = 0

    /**
     * 当前播放是否走 SMB 数据源。
     *
     * WebDAV 走 Media3 自带的 HttpDataSource，字节数不经过这里——不标记的话，
     * `bytesRead` 恒为 0，缓冲卡住时会把「HTTP 慢」误报成「SMB 一个字节都没读到」。
     */
    @Volatile var active = false
    @Volatile var lastError: String? = null

    @Synchronized
    fun reset(active: Boolean = true) {
        this.active = active
        bytesRead = 0
        readCalls = 0
        openCalls = 0
        openCostMs = 0
        firstReadCostMs = -1
        reconnects = 0
        lastError = null
    }

    // 计数统一在对象锁内累加。@Volatile 只保证可见性，+= / ++ 是读-改-写，
    // 播放器的 IO 线程与统计刷新并发时会丢计数（reset 用的也是这把锁）。
    @Synchronized fun addRead(n: Int) {
        bytesRead += n
        readCalls++
    }

    @Synchronized fun incOpen() { openCalls++ }

    @Synchronized fun addOpenCost(ms: Long) { openCostMs += ms }

    @Synchronized fun incReconnect() { reconnects++ }

    @Synchronized fun noteFirstRead(ms: Long) {
        if (firstReadCostMs < 0) firstReadCostMs = ms
    }

    /**
     * 文案走资源键，调用方传 [Resources] 决定语言；纯统计对象本身不持有 Context，
     * 与 [HttpIoStats] 对齐。[lastError] 是异常原文，各语言都不翻译。
     */
    @Synchronized
    fun summary(res: android.content.res.Resources): String = when {
        !active -> ""
        bytesRead <= 0 -> {
            val errTail = lastError?.let { res.getString(R.string.player_io_last_error_fmt, it.take(60)) } ?: ""
            res.getString(R.string.player_io_zero_smb_fmt, openCalls, openCostMs, errTail)
        }
        else -> {
            val avgKb = if (readCalls > 0) bytesRead / 1024 / readCalls.toLong() else 0L
            val re = if (reconnects > 0) res.getString(R.string.player_io_reconnect_fmt, reconnects) else ""
            res.getString(
                R.string.player_io_read_fmt,
                bytesRead / 1024.0 / 1024.0,
                readCalls,
                avgKb,
                firstReadCostMs,
                re,
            )
        }
    }
}

/**
 * WebDAV 直连（Media3 HttpDataSource）的读取统计，字段与 [SmbIoStats] 对齐。
 *
 * WebDAV 没有自研 DataSource，字节数不经过 [SmbIoStats]；不统计的话，缓冲卡住时
 * 播放页提示只能写「已等待 Ns」，12 秒超时判定又必须区分「一个字节都没到」
 * （取流断了）和「数据还在流、只是慢」（继续等）——WebDAV 场景下这条判定
 * 之前恒等于「0 字节」，会把正在慢速下载的大文件误报成读取超时。
 * 这里挂一个 TransferListener 把每次 bytesTransferred 累进同一套对象，
 * 让 12 秒超时、缓冲提示在两条协议下走同一段逻辑。
 *
 * 2.3.4 起 `WebDavDataSource` 经预读缓冲（256KB/块）供给数据，只在该块从网络填充完成时
 * 调一次 `bytesTransferred(filled)`——所以本对象 `readCalls` 与 [SmbIoStats] /
 * `NfsIoStats` 一样表示「实际向存储读块的次数」，不再是 ExoPlayer `read()` 调用次数。
 */
object HttpIoStats {

    @Volatile var bytesRead = 0L
    @Volatile var readCalls = 0
    @Volatile var firstReadCostMs = -1L

    /**
     * 本轮统计的起点（开机时长口径）。
     *
     * 以前这里直接存 `System.currentTimeMillis()`，再按「首包 %dms」展示，
     * 电视上会看到 `首包 1796949425847ms` 这种 57 年的数字——把系统时钟当成了耗时。
     * 现在只存起点，展示时算差值。
     */
    private var startedAtMs = SystemClock.elapsedRealtime()

    @Synchronized
    fun reset() {
        bytesRead = 0
        readCalls = 0
        firstReadCostMs = -1L
        startedAtMs = SystemClock.elapsedRealtime()
    }

    @Synchronized
    fun addTransfer(n: Int) {
        if (n <= 0) return
        if (firstReadCostMs < 0) {
            val now = SystemClock.elapsedRealtime()
            // 没走 reset 就被调用（理论上不该有）时，把起点补成「现在」，宁可显示 0 也不显示天文数字
            if (startedAtMs <= 0L || startedAtMs > now) startedAtMs = now
            firstReadCostMs = now - startedAtMs
        }
        bytesRead += n
        readCalls++
    }

    fun summary(res: android.content.res.Resources): String = when {
        bytesRead <= 0 -> res.getString(R.string.player_io_zero_http_fmt, readCalls)
        else -> {
            val avgKb = if (readCalls > 0) bytesRead / 1024 / readCalls.toLong() else 0L
            res.getString(
                R.string.player_io_read_fmt,
                bytesRead / 1024.0 / 1024.0,
                readCalls,
                avgKb,
                firstReadCostMs,
                "",
            )
        }
    }
}

/**
 * 让 ExoPlayer 从 SMB 共享读取视频。
 *
 * ## 为什么不用 FileDataSource
 *
 * ExoPlayer 自带的 `FileDataSource` 只认 `file://`；SMB 没有可挂载路径，必须自己实现
 * [DataSource]。播放器要反复 seek，所以底层用 [SmbFile] 做随机读，而不是顺序流。
 *
 * ## 为什么必须自带预读（「一直加载不出画面」的根因）
 *
 * ExoPlayer 解封装时每次只向 DataSource 要 **8~64KB**，而每一次 read 都是一个 SMB2
 * READ 往返。电视的 SMB 单次往返常在几十毫秒，64KB/50ms ≈ 1.2MB/s——高码率片源
 * 的缓冲永远追不上消耗，表现就是**进度条一直转、画面一直不出**。
 * 1.7.6 用「一次向 NAS 要一大块、后续小块请求从内存供给」把往返次数降到 1/8~1/64，
 * 2.0 初版把这个细节丢了，于是「能扫库、能出海报、就是播不动」。
 *
 * ## 为什么块大小从 512KB 提到 1MB（2.1.88，「大文件频繁转圈」）
 *
 * 吞吐 ≈ 块大小 / 往返耗时。512KB 在 40ms 往返下只有 ≈102Mbps，而 4K remux 常在
 * 100Mbps 上下——供给贴着码率走，缓冲攒不满又耗不完，于是隔一会儿转一次圈。
 * 1MB 把上限翻倍到 ≈205Mbps。不是所有 NAS 都给 1MB（SMB2 协商的 MaxReadSize 可能
 * 只有 512KB，服务端静默截断），所以配 [PrefetchPolicy] 自适应回退。
 *
 * ## 为什么 read() 要自己重连，而不是把异常抛给 ExoPlayer
 *
 * DataSource 一旦抛 IOException，ExoPlayer 只会做有限次重试，然后终止播放。而 SMB
 * 这条链路上「连接被回收」是常态：SMBJ 的 socket 读超时会直接关掉整条连接，
 * 用户暂停一会儿、缓冲区攒满、或者 NAS 短暂抖动，回来时连接就没了。把这种情况
 * 抛给上面的结果就是「播几分钟进一次加载」「退出再播全失败」。所以这里把
 * 「作废连接 → 按原偏移重新打开 → 接着读」整段收在 [read] 里面，对外表现为
 * 一次稍微慢一点的读。
 *
 * ## URI 约定
 *
 * `smb://<serverId>/<共享内相对路径>`：authority 只标记来源服务器，路径走 [Uri.getPath]。
 */
@UnstableApi
class SmbDataSource(
    private val pool: SmbPool,
    private val server: SmbServer,
) : BaseDataSource(/* isNetwork = */ true) {

    private var handle: SmbFile? = null
    private var openedUri: Uri? = null

    /** 共享内相对路径。断线重连要按原路径重新打开，所以必须留着 */
    private var path: String = ""
    private var readPosition = 0L
    private var bytesRemaining = C.LENGTH_UNSET.toLong()

    /** transferStarted 是否已调用：成功才配对 transferEnded，否则监听链会拿到 null DataSpec */
    private var transferring = false

    /**
     * [close] 是否已经跑过。
     *
     * `@Volatile`：`read()` 在 ExoPlayer 的 loading 线程上跑，`close()` 可能来自另一线程
     * （播放器释放 / 换片），必须让 read 侧看到最新值。
     * 用途见 [reattach]：重连时新开的句柄在落库前要拿它判一次，否则就是句柄泄漏。
     */
    @Volatile
    private var closed = false

    private var prefetch = ByteArray(0)
    private var prefetchStart = -1L
    private var prefetchLength = 0

    /**
     * 当前单次请求量上限。2.1.88 起从固定 512KB 变为 1MB + 自适应回退，
     * 块越大吞吐上限越高（吞吐 ≈ 块 / 往返耗时），见 [PrefetchPolicy]。
     */
    private var prefetchCap = PrefetchPolicy.BLOCK_BYTES

    /** 连续短读计数，达到 2 次即认为服务端上限更小，降到实际值 */
    private var shortStreak = 0

    override fun open(dataSpec: DataSpec): Long {
        val beginAt = System.nanoTime()

        val target = dataSpec.uri.path?.trimStart('/').orEmpty()
        if (target.isBlank()) {
            throw DataSourceException(
                SmbException(
                    "SMB URI has no path: ${dataSpec.uri}",
                    text = text(TextId.PLAYER_SMB_URI_NO_PATH, dataSpec.uri.toString()),
                ),
                PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            )
        }

        path = target
        openedUri = dataSpec.uri
        // 同一个实例可以被重新 open（ExoPlayer 复用 DataSource 时会这样），
        // 上一次的 close() 留下的标记必须清掉，否则第一次重连就会被当成「已关闭」
        closed = false
        val file = openHandle(target)
        handle = file

        val length = file.size
        // 长度未知（有些 NAS 拒绝 FILE_STANDARD_INFORMATION）时绝不能当成 0：
        // 那会让第一次 read 直接返回 EOF，所有 extractor 都认不出容器格式
        val start = when {
            length < 0 -> dataSpec.position
            dataSpec.position > length -> length
            else -> dataSpec.position
        }
        readPosition = start
        bytesRemaining = if (length < 0) Long.MAX_VALUE else length - start
        prefetchStart = -1L
        prefetchLength = 0
        // 换片 / seek 重开时自适应结果作废：新位置未必是同一台 NAS 的同一上限，
        // 重新按 1MB 试探后按实际返回量收
        prefetchCap = PrefetchPolicy.BLOCK_BYTES
        shortStreak = 0

        SmbIoStats.addOpenCost((System.nanoTime() - beginAt) / 1_000_000)

        transferStarted(dataSpec)
        transferring = true
        return if (length < 0) C.LENGTH_UNSET.toLong() else bytesRemaining
    }

    /**
     * 打开文件句柄，失败时作废连接再试一次。
     *
     * 「打不开」有两种：文件真没了（不重试，直接报找不到），和连接废了（必须重试）。
     * 后者在暂停、缓冲攒满之后很常见——SMBJ 的连接会被自己的 socket 超时关掉，
     * 连接池里那条已经不可用，重试前必须先 [SmbPool.invalidate] 把它摘干净。
     */
    private fun openHandle(target: String): SmbFile {
        var last: Exception? = null
        for (attempt in 0 until OPEN_ATTEMPTS) {
            SmbIoStats.incOpen()
            try {
                return pool.with(server) { conn -> conn.open(target) }
            } catch (e: SmbException) {
                if (e.notFound) {
                    SmbIoStats.lastError = e.message
                    throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
                }
                last = e
            } catch (e: Exception) {
                last = e
            }
            SmbIoStats.lastError = last?.message ?: last?.javaClass?.simpleName
            Log.w(TAG, "打开 ${server.display}/$target 失败，作废连接后重试（第 ${attempt + 1} 次）：${last?.message}")
            pool.invalidate(server)
        }
        throw DataSourceException(
            last ?: SmbException(
                "open failed: $target",
                text = text(TextId.PLAYER_SMB_OPEN_FAILED, target),
            ),
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        )
    }

    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        if (handle == null) return C.RESULT_END_OF_INPUT

        val toRead = if (bytesRemaining == Long.MAX_VALUE) {
            length
        } else {
            minOf(length.toLong(), bytesRemaining).toInt()
        }
        if (toRead <= 0) return eof()

        // 命中预读缓冲：后续小块请求零往返
        serveFromPrefetch(target, offset, toRead)?.let { return it }

        // 真正去 NAS 要数据。连接中途死掉时在这里原地重连，对 ExoPlayer 完全透明——
        // 直接把异常抛出去，播放就终止了，用户看到的是「播几分钟就卡住/失败」。
        var attempt = 0
        // 长度未知时不能「一次 0 字节就认 EOF」：那可能是连接半死，会被误判成播完
        // 并触发自动下一集。连续两次读到 0 才收尾，中间给一次就地重连的机会。
        var zeroReadStreak = 0
        while (true) {
            val file = handle ?: return C.RESULT_END_OF_INPUT
            var reason: String
            try {
                val n = readFromServer(file, target, offset, toRead)
                if (n > 0) return n
                zeroReadStreak++
                // 0 / -1 = 服务器说没数据了。已知长度却还有剩余时先怀疑连接半死：
                // 重连再读一次，两次都读不到才认 EOF（否则会把「断线」当成「播完」）。
                if (bytesRemaining == Long.MAX_VALUE) {
                    // 长度未知：没有「还剩多少」可以证明它没读完，连续两次 0 字节只能收尾。
                    // 这条分支的语义保持不变。
                    if (zeroReadStreak >= 2) return eof()
                } else if (attempt >= RECOVER_ATTEMPTS) {
                    // 已知总长、且 bytesRemaining > 0（否则上面就 return 了）：
                    // 文件**还没读完**，只是连接给不出数据。
                    //
                    // 这里以前 return eof()，而 eof() 把 bytesRemaining 置 0 并返回
                    // C.RESULT_END_OF_INPUT —— 对 ExoPlayer 那是「流正常结束」的语义：
                    //   STATE_ENDED → saveProgress() 落盘（断点过 95% 就标记已看）
                    //   → autoNextEpisode 自动跳下一集。
                    // 用户看到的是「看到一半自己跳到下一集，而且上一集显示已看完」，
                    // 是 NAS 抖动时最容易复现、也最难解释的一类投诉。
                    //
                    // 现在如实上报成网络错误，交给上层处理（PlayerState.onPlayerError
                    // 已有「自动重试一次」的逻辑）。先作废这条连接，避免重试时又拿到它。
                    pool.invalidate(server)
                    throw DataSourceException(
                        SmbException(
                            "zero reads: ${attempt + 1}, $bytesRemaining bytes left",
                            text = text(
                                TextId.PLAYER_SMB_ZERO_READ,
                                attempt + 1,
                                bytesRemaining,
                            ),
                        ),
                        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    )
                }
                reason = "读到 0 字节"
            } catch (e: Exception) {
                SmbIoStats.lastError = e.message ?: e.javaClass.simpleName
                if (e is SmbException && e.notFound) {
                    throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
                }
                if (attempt >= RECOVER_ATTEMPTS) {
                    Log.w(TAG, "读取在 $readPosition 处彻底失败（重连 $attempt 次）", e)
                    throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
                }
                reason = e.message ?: e.javaClass.simpleName
            }
            // 重连本身失败就是终局：再重试也只是把同一个错误多撞几次
            attempt++
            try {
                reattach(reason)
            } catch (re: Exception) {
                throw DataSourceException(re, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
            }
        }
    }

    /** 预读缓冲命中返回字节数；没命中返回 null */
    private fun serveFromPrefetch(target: ByteArray, offset: Int, toRead: Int): Int? {
        if (readPosition < prefetchStart) return null
        if (readPosition >= prefetchStart + prefetchLength) return null
        val inBuffer = (readPosition - prefetchStart).toInt()
        val n = minOf(toRead, prefetchLength - inBuffer)
        if (n <= 0) return null
        System.arraycopy(prefetch, inBuffer, target, offset, n)
        advance(n)
        return n
    }

    /** 一次底层读取（含预读填充），顺带记录统计 */
    private fun readFromServer(file: SmbFile, target: ByteArray, offset: Int, toRead: Int): Int {
        // 调用方要得比预读块还大：直接按请求大小读，不做中间拷贝
        if (toRead >= prefetchCap) {
            val beginAt = System.nanoTime()
            val n = file.read(readPosition, target, offset, toRead)
            if (n > 0) {
                SmbIoStats.addRead(n)
                // 大块直读也要记首包，否则「第一次请求就 ≥1MB」时统计里恒显示「首包 -1ms」
                SmbIoStats.noteFirstRead((System.nanoTime() - beginAt) / 1_000_000)
                advance(n)
            }
            return n
        }

        // 小块请求：一次向 NAS 要一整个预读块（2.1.88 起 1MB），再从缓冲里供给本次请求
        if (prefetch.size < prefetchCap) prefetch = ByteArray(prefetchCap)
        val want = if (bytesRemaining == Long.MAX_VALUE) {
            prefetchCap
        } else {
            minOf(prefetchCap.toLong(), bytesRemaining).toInt()
        }
        val beginAt = System.nanoTime()
        val filled = file.read(readPosition, prefetch, 0, want)
        if (filled <= 0) return filled
        SmbIoStats.addRead(filled)
        prefetchStart = readPosition
        prefetchLength = filled

        // 服务端协商的 MaxReadSize 可能小于 1MB（静默截断）。连续两次拿不满就降到
        // 实际值，别每读一次都白要一倍——见 PrefetchPolicy 的注释与单测。
        PrefetchPolicy.evaluate(
            current = prefetchCap,
            want = want,
            filled = filled,
            remaining = bytesRemaining,
            streak = shortStreak,
        ).let {
            prefetchCap = it.capBytes
            shortStreak = it.shortStreak
        }

        val n = minOf(toRead, filled)
        System.arraycopy(prefetch, 0, target, offset, n)
        advance(n)
        SmbIoStats.noteFirstRead((System.nanoTime() - beginAt) / 1_000_000)
        return n
    }

    /**
     * 连接断了：作废这条连接，按当前偏移重新打开，接着往下供数据。
     *
     * 这是「播到一半进加载 / 退出再回来全播不了」的正面解法。以前 read() 一失败就把
     * 异常抛给 ExoPlayer，播放直接终止；而连接池里那条死连接没人主动作废，下一次
     * open() 还会撞上它——于是「所有视频都播不了」。现在在这里闭环：作废 → 重连 →
     * 同一个偏移继续读，ExoPlayer 只会感觉到这一次 read() 慢了一点。
     */
    private fun reattach(reason: String) {
        Log.w(TAG, "SMB 读取中断（$reason），在 $readPosition 处重连")
        runCatching { handle?.close() }
        handle = null
        // 缓冲里的数据对应的是断线前的连接，偏移虽然还是对的，但保守起见丢掉重读
        prefetchStart = -1L
        prefetchLength = 0
        pool.invalidate(server)
        val fresh = openHandle(path)
        // 落库前必须再看一眼 closed（2.2.9，P1-3）。竞态窗口：
        //   1) read() 捕获异常进来，这里刚 openHandle() 拿到一个**新句柄**；
        //   2) 与此同时另一线程的 close() 已经执行过 handle?.close()（那时 handle 还是 null
        //      或旧句柄）、随后把 path 置空、handle 置 null；
        //   3) 这个新句柄直接赋给 handle 就再无引用 —— SMB 文件句柄泄漏，
        //      SmbConnection.openHandles 计数不归零 → 连接被池判 busy → **永不回收**，
        //      NAS 侧看到一条常驻会话（「连接池慢性泄漏」）。
        // 关掉它并如实报错，让 ExoPlayer 走正常的「已释放」路径。
        if (closed) {
            runCatching { fresh.close() }
            throw SmbException("closed", text = text(TextId.PLAYER_SMB_CLOSED))
        }
        handle = fresh
        SmbIoStats.incReconnect()
    }

    private fun eof(): Int {
        bytesRemaining = 0
        return C.RESULT_END_OF_INPUT
    }

    private fun advance(n: Int) {
        readPosition += n
        if (bytesRemaining != Long.MAX_VALUE) bytesRemaining -= n
        bytesTransferred(n)
    }

    override fun getUri(): Uri? = openedUri

    override fun close() {
        // 先立标记再关句柄：read() 侧的重连路径会拿它判断「这条数据源已经不要了」，
        // 顺序反过来就又留出一个「新句柄刚建好、close 还没看到」的窗口
        closed = true
        try {
            handle?.close()
        } finally {
            handle = null
            openedUri = null
            path = ""
            readPosition = 0L
            bytesRemaining = C.LENGTH_UNSET.toLong()
            prefetchStart = -1L
            prefetchLength = 0
            // 只在真正开启过传输时配对调用：open() 失败后紧接着 close() 时若仍调用，
            // 监听链会拿到 null DataSpec 抛 NPE，把真正的 SMB 错误顶掉
            if (transferring) {
                transferring = false
                runCatching { transferEnded() }
            }
        }
    }

    /** 一个 URI 对应一条连接；ExoPlayer 换片时新建实例，不共享句柄。 */
    @UnstableApi
    class Factory(
        private val pool: SmbPool,
        private val server: SmbServer,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = SmbDataSource(pool, server)
    }

    private companion object {
        const val TAG = "ElevenTV"

        /**
         * open 失败时最多试几次（含第一次）。
         *
         * 只留 2 次：连接池内部已经带了「掉线→重建」的一次重试，这里再加一次是为了兜住
         * 「重建出来的连接刚好也赶上 NAS 抽风」。再往上加没有收益——NAS 真不在线时，
         * 每次尝试都要等一次 TCP 超时，试得越多，用户盯着黑屏等得越久。
         */
        const val OPEN_ATTEMPTS = 2

        /** 单次 read() 里最多重连几次。够扛过「暂停很久后连接被回收」，又不至于卡死 */
        const val RECOVER_ATTEMPTS = 2
    }
}
