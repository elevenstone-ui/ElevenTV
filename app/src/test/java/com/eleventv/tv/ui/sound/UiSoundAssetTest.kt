package com.eleventv.tv.ui.sound

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 界面音效资源的静态校验。
 *
 * 为什么值得为两个 wav 写测试：SoundPool 加载失败是**完全静默**的（play 返回 0，
 * logcat 什么都没有），SplashSound 就吃过一次亏——资源 URI 写错，表现只是「没有声音」，
 * 排查时连方向都没有。这里在编译期把格式钉死，避免生成脚本改坏后又要靠耳朵找问题。
 *
 * 校验项对应 SoundPool 的实际要求：16-bit PCM、单声道、WAV 容器。
 */
class UiSoundAssetTest {

    private fun readWav(name: String): ByteArray {
        val f = File("src/main/res/raw/$name.wav")
        assertTrue("音效文件不存在：${f.absolutePath}（先跑 python3 tools/make_ui_sound.py）", f.exists())
        return f.readBytes()
    }

    @Test
    fun `两个音效都是合法的 48k 单声道 16bit WAV`() {
        listOf("ui_move", "ui_select").forEach { name ->
            val b = readWav(name)

            assertEquals("$name 容器必须是 RIFF", "RIFF", String(b, 0, 4, Charsets.US_ASCII))
            assertEquals("$name 必须是 WAVE", "WAVE", String(b, 8, 4, Charsets.US_ASCII))
            assertEquals("$name 的 fmt 块长度必须是 16", 16, u16(b, 16))
            assertEquals("$name 必须是 PCM（audioFormat = 1）", 1, u16(b, 20))
            assertEquals("$name 必须是单声道", 1, u16(b, 22))
            assertEquals("$name 采样率必须是 48000", 48000, u32(b, 24))
            assertEquals("$name 必须是 16 bit", 16, u16(b, 34))
        }
    }

    @Test
    fun `焦点音效足够短——连按时不会糊成一片`() {
        val ms = durationMs(readWav("ui_move"))
        assertTrue("ui_move 时长 ${ms}ms 超过 60ms，遥控器连按会叠成噪音", ms <= 60)
    }

    @Test
    fun `点击音效比焦点音效长但仍在 150ms 内`() {
        val moveMs = durationMs(readWav("ui_move"))
        val selectMs = durationMs(readWav("ui_select"))
        assertTrue("ui_select($selectMs ms) 应长于 ui_move($moveMs ms)", selectMs > moveMs)
        assertTrue("ui_select 时长 ${selectMs}ms 超过 150ms 会拖慢操作反馈", selectMs <= 150)
    }

    @Test
    fun `两个音效都不是静音`() {
        listOf("ui_move", "ui_select").forEach { name ->
            val b = readWav(name)
            // 找 data 块起点后取峰值
            var peak = 0
            var i = 12
            while (i + 8 <= b.size) {
                val id = String(b, i, 4, Charsets.US_ASCII)
                val size = u32(b, i + 4)
                if (id == "data") {
                    var p = i + 8
                    while (p + 1 < b.size && p < i + 8 + size) {
                        val v = ((b[p + 1].toInt() shl 8) or (b[p].toInt() and 0xFF)).toShort().toInt()
                        if (Math.abs(v) > peak) peak = Math.abs(v)
                        p += 2
                    }
                    break
                }
                i += 8 + size + (size and 1)
            }
            assertTrue("$name 峰值只有 $peak，接近静音——生成脚本可能写坏了", peak > 3000)
        }
    }

    @Test
    fun `点击音是下行收束——上滑滑音会被听成轻佻`() {
        val pcm = pcmSamples(readWav("ui_select"))
        val seg = pcm.size / 5
        val head = zeroCrossFreq(pcm, 0, seg)
        val tail = zeroCrossFreq(pcm, pcm.size - seg, seg)
        // 2.1.85 那版是 1.5k→2.6k 的上滑，实听被判「轻佻」；确认音必须是下沉或持平。
        assertTrue("点击音头部 ${head}Hz → 尾部 ${tail}Hz，不能上滑", tail <= head * 1.02)
        // 下行幅度也不能太大，否则像「咻」一声的转场音而不是落定。
        // 下限只能放到 0.30：现用的两段音（2.1.87 起）头段含 1600Hz 轻击，
        // 过零率被拉高（实测 1212→507Hz ≈ 0.42），单段音则是 0.78（A）/ 0.90（C）。
        assertTrue("点击音下坠过多（${head}Hz → ${tail}Hz），会变成滑音效果", tail >= head * 0.30)
    }

    private fun pcmSamples(b: ByteArray): IntArray {
        var i = 12
        while (i + 8 <= b.size) {
            val id = String(b, i, 4, Charsets.US_ASCII)
            val size = u32(b, i + 4)
            if (id == "data") {
                val out = IntArray(size / 2)
                for (k in out.indices) {
                    val p = i + 8 + k * 2
                    if (p + 1 >= b.size) break
                    out[k] = ((b[p + 1].toInt() shl 8) or (b[p].toInt() and 0xFF)).toShort().toInt()
                }
                return out
            }
            i += 8 + size + (size and 1)
        }
        return IntArray(0)
    }

    /** 用过零率估主导频率，够用来判断音高走向（不需要 FFT） */
    private fun zeroCrossFreq(pcm: IntArray, from: Int, len: Int): Int {
        var zc = 0
        for (k in from + 1 until from + len) {
            if ((pcm[k - 1] < 0) != (pcm[k] < 0)) zc++
        }
        return (zc * 48000 / 2) / len
    }

    private fun durationMs(b: ByteArray): Int {
        val bytesPerSec = u32(b, 28)
        var i = 12
        while (i + 8 <= b.size) {
            val id = String(b, i, 4, Charsets.US_ASCII)
            val size = u32(b, i + 4)
            if (id == "data") return (size * 1000) / bytesPerSec
            i += 8 + size + (size and 1)
        }
        return 0
    }

    private fun u16(b: ByteArray, i: Int): Int =
        (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)

    private fun u32(b: ByteArray, i: Int): Int =
        (b[i].toInt() and 0xFF) or
            ((b[i + 1].toInt() and 0xFF) shl 8) or
            ((b[i + 2].toInt() and 0xFF) shl 16) or
            ((b[i + 3].toInt() and 0xFF) shl 24)
}
