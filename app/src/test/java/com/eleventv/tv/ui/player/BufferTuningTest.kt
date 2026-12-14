package com.eleventv.tv.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 钉住 [BufferTuning] 的参数关系。
 *
 * 为什么值得测：`DefaultLoadControl` 在构造时会断言
 * `maxBufferMs >= minBufferMs >= bufferForPlaybackMs`，参数写反**不是播放异常，而是
 * ExoPlayer 构造直接抛 IllegalArgumentException**——表现是「点开任何视频都闪退」。
 * 这套断言在编译测试阶段就能拦住，不用真机点。
 *
 * 同时钉住 2.1.88 针对「大文件频繁转圈」的三个决策，防止后来者无意间调回旧值：
 * 恢复门槛必须短、字节预算必须有硬上限、回退缓冲不能挤占前向。
 */
class BufferTuningTest {

    @Test
    fun `时间阈值必须满足 ExoPlayer 的构造断言`() {
        assertTrue(
            "maxBufferMs(${BufferTuning.MAX_BUFFER_MS}) 必须 >= minBufferMs(${BufferTuning.MIN_BUFFER_MS})",
            BufferTuning.MAX_BUFFER_MS >= BufferTuning.MIN_BUFFER_MS,
        )
        assertTrue(
            "minBufferMs 必须 >= 起播门槛",
            BufferTuning.MIN_BUFFER_MS >= BufferTuning.BUFFER_FOR_PLAYBACK_MS,
        )
        assertTrue(
            "minBufferMs 必须 >= 重缓冲门槛",
            BufferTuning.MIN_BUFFER_MS >= BufferTuning.BUFFER_FOR_REBUFFER_MS,
        )
        assertTrue("回退缓冲不能为负", BufferTuning.BACK_BUFFER_MS >= 0)
        assertTrue("分配粒度必须为正", BufferTuning.ALLOCATION_SIZE > 0)
    }

    @Test
    fun `恢复门槛要足够短——它直接等于转圈时长`() {
        // 2.5s 时代用户感知是「卡住之后还要等两秒多」；1.5s 内是可接受的
        assertTrue(
            "重缓冲门槛 ${BufferTuning.BUFFER_FOR_REBUFFER_MS}ms 过长，转圈会显得迟钝",
            BufferTuning.BUFFER_FOR_REBUFFER_MS <= 1_500,
        )
        // 也不能太短：恢复太快会「刚播两帧又空」，抖成幻灯片
        assertTrue(
            "重缓冲门槛 ${BufferTuning.BUFFER_FOR_REBUFFER_MS}ms 过短，容易反复起停",
            BufferTuning.BUFFER_FOR_REBUFFER_MS >= 1_000,
        )
    }

    @Test
    fun `字节预算必须有硬上限——时间优先会让 4K 爬到 750MB`() {
        assertTrue("2GB 内存机器上预算不能再涨", BufferTuning.TARGET_BUFFER_BYTES <= 192 * 1024 * 1024)
        assertTrue("预算也不该缩回 96MB 以下", BufferTuning.TARGET_BUFFER_BYTES >= 96 * 1024 * 1024)
        assertTrue("必须关掉时间优先，否则预算形同虚设", !BufferTuning.PRIORITIZE_TIME)
    }

    @Test
    fun `回退缓冲不挤占前向且覆盖一次误按后退`() {
        assertTrue("回退缓冲必须远小于前向时间下限", BufferTuning.BACK_BUFFER_MS < BufferTuning.MIN_BUFFER_MS)
        // 播放器后退键一次跳 10s（SEEK_STEP），15s 能覆盖一次
        assertTrue("回退缓冲 ${BufferTuning.BACK_BUFFER_MS}ms 连一次后退都覆盖不了", BufferTuning.BACK_BUFFER_MS >= 10_000)
    }

    @Test
    fun `分配粒度要能整除预算`() {
        assertEquals(
            "分配粒度必须能整除预算，否则最后一个 allocation 会被浪费",
            0,
            BufferTuning.TARGET_BUFFER_BYTES % BufferTuning.ALLOCATION_SIZE,
        )
        val allocations = BufferTuning.TARGET_BUFFER_BYTES / BufferTuning.ALLOCATION_SIZE
        assertTrue("allocation 数量 $allocations 过多，碎片与 GC 压力会回来", allocations <= 256)
    }
}
