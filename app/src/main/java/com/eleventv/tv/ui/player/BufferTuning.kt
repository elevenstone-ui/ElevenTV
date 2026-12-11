package com.eleventv.tv.ui.player

/**
 * 点播缓冲参数（2.1.88「大文件频繁转圈」重调后的最终值）。
 *
 * 抽成 object 而不是直接写在 [PlayerState.newLoadControl] 里，是为了让
 * `BufferTuningTest` 能在 JVM 上钉住这些关系——ExoPlayer 的 `DefaultLoadControl`
 * 会在构造时断言参数顺序，写错就是**播放器一构造就崩**，而这类错误单测之外很难发现。
 *
 * ## 三个参数各管什么
 *
 * - [BUFFER_FOR_PLAYBACK_MS]：起播门槛。点播放到出画面的时间基本由它决定，1.2s 是
 *   局域网 4K（约 100Mbps，1.2s ≈ 15MB）在千兆网下的实际能攒够的时间。
 * - [BUFFER_FOR_REBUFFER_MS]：卡顿后重新攒多少才恢复播放。**这个值直接决定转圈时长**，
 *   原 2.5s 砍到 1.5s，恢复快 40%。
 * - [TARGET_BUFFER_BYTES]：字节预算。集中在这里是因为 A9F / 2GB 盒子的内存上限是硬的。
 *
 * ## 为什么时间阈值不再是硬要求（[PRIORITIZE_TIME] = false）
 *
 * 时间优先时，`minBufferMs = 60s` 会压过字节预算：4K remux 100Mbps 下 60s 就是
 * **750MB**，分配器一路往上爬，2GB 内存的机器上表现为 GC 抖动、掉帧、被杀。
 * 改成大小优先后，高码率下按 128MB 停（约 10s 缓冲，够吸收秒级抖动），
 * 低码率下按 120s 停（约 96MB）——两头都不失控，且加载从「攒满再停」变成
 * 「细水长流」，反而更平滑。
 */
object BufferTuning {

    /** 前向缓冲时间下限：低码率下到这么多就停（高码率会被 [TARGET_BUFFER_BYTES] 先截住） */
    const val MIN_BUFFER_MS = 60_000

    /** 前向缓冲时间上限 */
    const val MAX_BUFFER_MS = 120_000

    /** 起播门槛：攒够这么多就能出画面 */
    const val BUFFER_FOR_PLAYBACK_MS = 1_200

    /** 卡顿后恢复门槛：决定转圈时长，2.1.88 由 2.5s 降到 1.5s */
    const val BUFFER_FOR_REBUFFER_MS = 1_500

    /** 媒体数据字节预算：2.1.88 由 96MB 提到 128MB */
    const val TARGET_BUFFER_BYTES = 128 * 1024 * 1024

    /** 回退缓冲（已播部分）：只留够一次误按后退，2.1.88 由 60s 降到 15s */
    const val BACK_BUFFER_MS = 15_000

    /** true = 时间阈值优先（可越过字节预算）；false = 字节预算是硬上限 */
    const val PRIORITIZE_TIME = false

    /** 分配粒度：128MB / 256KB = 512 个 allocation 碎片太多，收到 1MB */
    const val ALLOCATION_SIZE = 1024 * 1024
}
