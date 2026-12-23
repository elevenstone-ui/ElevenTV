package com.eleventv.tv.ui.player

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink

/**
 * 播放器的渲染器工厂（2.4.15：音频直通开关）。
 *
 * Media3 1.11 的 [DefaultAudioSink.Builder] 带 `Context` 构造时，内部会用
 * `AudioCapabilitiesReceiver` 动态查询当前音频输出设备（HDMI / 电视扬声器）实际支持的
 * 直通编码（AC3 / EAC3 / DTS 等），设备声明支持就直接输出原始比特流给功放。
 *
 * - 开关打开：走 `Builder(context)`，让 Media3 按设备真实能力直通；
 * - 开关关闭（默认）：强制只声明 PCM 能力，所有音频都先由电视解码成 PCM 再输出，
 *   兼容性最好，避免某些设备「显示支持直通但实际没声音 / 卡顿」。
 *
 * 注意：`Builder()` 无参构造与 `setAudioCapabilities` 在 Media3 1.11 已标记废弃
 * （仅在没有 Context 时生效），但带 Context 的构造没有公开的「只给 PCM」入口，
 * 这里沿用官方保留的兼容路径并局部压制废弃警告；项目锁定 1.11.1，升级 Media3 时
 * 需回来复核（改用带 Context 构造的 provider 覆盖能力）。
 */
@UnstableApi
internal class ElevenRenderersFactory(
    context: Context,
    private val passthrough: Boolean,
) : DefaultRenderersFactory(context) {

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink {
        if (passthrough) {
            return DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioOutputPlaybackParameters(enableAudioTrackPlaybackParams)
                .build()
        }
        return buildPcmOnlySink(enableFloatOutput, enableAudioTrackPlaybackParams)
    }

    @Suppress("DEPRECATION")
    private fun buildPcmOnlySink(
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink = DefaultAudioSink.Builder()
        .setAudioCapabilities(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES)
        .setEnableFloatOutput(enableFloatOutput)
        .setEnableAudioOutputPlaybackParameters(enableAudioTrackPlaybackParams)
        .build()
}
