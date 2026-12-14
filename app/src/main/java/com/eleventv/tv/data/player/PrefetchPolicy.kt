package com.eleventv.tv.data.player

/**
 * SMB 预读块大小的自适应策略（纯逻辑，可单测）。
 *
 * ## 为什么块大小决定能不能播大文件
 *
 * ExoPlayer 解封装每次只向 DataSource 要 8~64KB，而每一次底层读都是一次 SMB2 READ
 * 往返。吞吐 ≈ 块大小 / 往返耗时，所以**块大小直接决定吞吐上限**：
 *
 * | 块大小 | 往返 40ms 时的吞吐 | 能喂多高码率 |
 * |---|---|---|
 * | 512KB | 12.8MB/s ≈ 102Mbps | 刚好卡在 4K remux（100Mbps 上下）临界 |
 * | 1MB   | 25.6MB/s ≈ 205Mbps | 有余量吸收抖动 |
 *
 * 2.1.88 前固定 512KB，实测「大文件频繁转圈」，就是因为吞吐刚好等于甚至略低于码率——
 * 缓冲永远在临界点上下抖，攒不满又耗不完，表现就是隔一会儿转一次圈。
 *
 * ## 为什么要自适应回退
 *
 * 1MB 不是所有 NAS 都给。SMB2 协商的 MaxReadSize 有的只有 512KB，服务端会静默截断
 * 返回（不是报错）。如果每次都硬要 1MB、只拿回 512KB，等于没改；更糟的是某些老设备
 * 会按较小值返回并让 SMBJ 走慢路径。所以：**连续两次只拿回一半以下，就把上限降到
 * 实际拿到的量**（向下取整到 64KB）。降下去就不再试探，避免每读一次都白要一倍的量。
 *
 * 文件尾的短读是正常的（剩余量本来就不足），不参与降级判定，否则播完一定被降。
 */
data class PrefetchPolicy(
    /** 下一轮向 NAS 请求的字节数上限 */
    val capBytes: Int,
    /** 连续短读计数；达到阈值才降级 */
    val shortStreak: Int,
) {
    companion object {
        /** 默认单次请求量：1MB（2.1.88 起，原 512KB） */
        const val BLOCK_BYTES = 1024 * 1024

        /** 降级下限：低于此值往返次数太多，吞吐还不如小块的稳定 */
        const val MIN_BYTES = 256 * 1024

        /** 连续几次短读才认定「服务端就是这个上限」 */
        private const val SHRINK_AFTER = 2

        /** 降级时向下对齐的粒度，避免出现 700KB 这种奇怪的值 */
        private const val ALIGN = 64 * 1024

        /**
         * @param current 当前上限
         * @param want 本轮请求量（已按剩余量夹过）
         * @param filled 实际读到多少
         * @param remaining 文件还剩多少字节（`Long.MAX_VALUE` = 长度未知）
         * @param streak 之前的连续短读次数
         */
        fun evaluate(
            current: Int,
            want: Int,
            filled: Int,
            remaining: Long,
            streak: Int,
        ): PrefetchPolicy {
            // 读失败（0 或负数）交给上层重连逻辑，不计入降级
            if (filled <= 0) return PrefetchPolicy(current, 0)

            // 读满了：链路跟得上，清零计数
            if (filled >= want) return PrefetchPolicy(current, 0)

            // 请求量已经被剩余字节夹住 → 尾部的短读是正常的
            if (remaining != Long.MAX_VALUE && remaining <= want.toLong()) {
                return PrefetchPolicy(current, 0)
            }

            val next = streak + 1
            if (next < SHRINK_AFTER) return PrefetchPolicy(current, next)

            val aligned = (filled / ALIGN) * ALIGN
            val shrunk = maxOf(MIN_BYTES, aligned)
            return PrefetchPolicy(minOf(current, shrunk), 0)
        }
    }
}
