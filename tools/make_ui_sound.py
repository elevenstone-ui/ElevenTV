"""生成界面音效（焦点移动 / 点击确认）。

焦点音效的三个硬约束决定了它必须这么做：

1. **短**。焦点移动在遥控器连按时每秒可发生 5~8 次，单个音效超过 60ms 就会糊成一片。
   焦点 tick 定 35ms，点击 95ms。
2. **可重叠**。快速移动时前后两声要能叠着响而不是排队，所以用 SoundPool 而非 ExoPlayer
   （后者每次 play 都要 prepare，几十毫秒延迟，听起来会「慢半拍」）。
3. **可用 PCM**。SoundPool 对 AAC 在 Android 9 上支持不一致（已知坑，见 SplashSound 注释），
   所以这里输出未压缩 WAV，代价只有几 KB。

音色选择：电视扬声器低频差，纯低频听不见，所以主音放在 0.7~1.2kHz 这一带
（既有音高感、又不至于靠高频硬挤出来）。两个音都配低八度泛音垫底，再加平滑衰减
包络，听感是「木质轻叩」而不是「电子蜂鸣」。

## 点击音不要用上滑

2.1.85 的点击音是 1.5k→2.6k 的**上滑**滑音，实听被判「轻佻」——上行滑音在心理
声学上就是「提问 / 提示 / 俏皮」的语气（游戏提示音、弹窗「叮」都是这个走向）。
确认音要的是「落定」，所以 2.1.86 改为**下行**：起音 1kHz 附近，30ms 内轻微沉到
730Hz，衰减更快、几乎没有高频成分。下行 + 短 = 开关「啪」地落位。

同一段代码能出三个候选（见 CANDIDATES），**默认打包的是 B（两段式）**：
A 太干净、存在感偏弱；C 太闷、小音量下几乎听不见；B 先一记高频轻击定位、
再一记 520Hz 闷响收尾，既清楚又不飘，2.1.87 起作为默认。

用法：python3 tools/make_ui_sound.py [--candidates]
输出：app/src/main/res/raw/ui_move.wav / ui_select.wav
      --candidates 时另写 tools/sound_candidates/*.wav 供人工试听挑选
"""

import math
import os
import struct
import sys
import wave

SR = 48000
OUT_DIR = "app/src/main/res/raw"
CAND_DIR = "tools/sound_candidates"


def envelope(t, dur, attack, tau):
    """起音用短线性斜坡（避免咔嗒），其后指数衰减。"""
    if t < attack:
        return t / attack
    return math.exp(-(t - attack) / tau)


def fade_tail(n, total, tail):
    """末尾强制归零，防止波形被截断产生爆音。"""
    remain = total - n
    return min(1.0, remain / tail) if tail > 0 else 1.0


def write(name, samples, out_dir=None):
    peak = max(abs(s) for s in samples) or 1.0
    norm = 0.82 / peak
    directory = out_dir or OUT_DIR
    os.makedirs(directory, exist_ok=True)
    path = f"{directory}/{name}.wav"
    with wave.open(path, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(SR)
        frames = bytearray()
        for s in samples:
            v = int(max(-1.0, min(1.0, s * norm)) * 32767)
            frames += struct.pack("<h", v)
        w.writeframes(bytes(frames))
    dur = len(samples) / SR * 1000
    print(f"{path}  {len(samples) * 2 / 1024:.1f} KB  {dur:.0f} ms")


def move_tick():
    """焦点移动：35ms。

    一个 2.3kHz 主音 + 1.15kHz 低八度泛音（补电视扬声器的低频缺口），
    再加 3ms 的极轻噪声作为「触感」起音。整体很短，连按不会糊。
    """
    total = int(SR * 0.035)
    out = []
    for n in range(total):
        t = n / SR
        e = envelope(t, total / SR, 0.002, 0.011)
        main = math.sin(2 * math.pi * 2300 * t)
        sub = 0.45 * math.sin(2 * math.pi * 1150 * t)
        # 噪声只在最初 3ms，音量极低，提供瞬态而非嘶声
        click_noise = 0.10 * (1 if (n * 7919) % 3 else -1) if t < 0.003 else 0.0
        out.append((0.62 * main + sub + click_noise) * e * fade_tail(n, total, int(SR * 0.006)))
    return out


def select_tock():
    """候选 A：72ms，木质「落定」。

    起音 980Hz，前 30ms 内轻微沉到 ~715Hz（下行 = 确认落定，上行会显得轻佻）。
    0.55 幅度的低八度（490→357Hz）撑住电视扬声器，极轻的二次谐波给起音一点「实」。
    衰减比旧版更快（tau 20ms）：短、干、不拖尾。
    """
    dur = 0.072
    total = int(SR * dur)
    out = []
    phase = 0.0
    for n in range(total):
        t = n / SR
        f = 980.0 * (1.0 - 0.27 * (t / dur) ** 0.8)
        phase += 2 * math.pi * f / SR
        e = envelope(t, dur, 0.0025, 0.020)
        main = math.sin(phase)
        sub = 0.55 * math.sin(phase * 0.5)
        body = 0.10 * math.sin(2 * phase)
        out.append((0.72 * main + sub + body) * e * fade_tail(n, total, int(SR * 0.008)))
    return out


def select_two_stage():
    """点击确认（默认，2.1.87 起）：8ms 轻击 + 低频落定的两段音，共 64ms。

    像老式遥控器的「嗒-哒」：先一记 1600Hz 的高频轻击定位（tau 2.8ms，极短），
    9ms 后一记 520Hz + 260Hz 的闷响收尾（tau 16ms）。两段叠成一个动作，
    比单记 tock 更清楚、更有「按下去了」的分量，又不带上滑的轻佻感。
    """
    dur = 0.064
    total = int(SR * dur)
    out = []
    for n in range(total):
        t = n / SR
        # 第一段：0~10ms 的轻击
        e1 = math.exp(-t / 0.0028) if t < 0.010 else 0.0
        n1 = math.sin(2 * math.pi * 1600 * t)
        # 第二段：9ms 处起的落定音
        t2 = t - 0.009
        e2 = envelope(t2, dur, 0.002, 0.016) if t2 > 0 else 0.0
        n2 = math.sin(2 * math.pi * 520 * t2) + 0.5 * math.sin(2 * math.pi * 260 * t2)
        s = 0.40 * n1 * e1 + 0.68 * n2 * e2
        out.append(s * fade_tail(n, total, int(SR * 0.008)))
    return out


def select_thud():
    """候选 C：84ms 的单记闷响，620Hz + 310Hz，衰减稍长（tau 28ms）。

    最厚、最"沉"、最接近电视系统自带确认音的性格；代价是在小音量下最容易听不见。
    """
    dur = 0.084
    total = int(SR * dur)
    out = []
    phase = 0.0
    for n in range(total):
        t = n / SR
        f = 620.0 * (1.0 - 0.16 * (t / dur) ** 0.7)
        phase += 2 * math.pi * f / SR
        e = envelope(t, dur, 0.003, 0.028)
        main = math.sin(phase)
        sub = 0.60 * math.sin(phase * 0.5)
        out.append((0.70 * main + sub) * e * fade_tail(n, total, int(SR * 0.010)))
    return out


CANDIDATES = {
    "a_tock": select_tock,
    "b_two_stage": select_two_stage,
    "c_thud": select_thud,
}


if __name__ == "__main__":
    write("ui_move", move_tick())
    # 默认打包 B（两段式）：2.1.87 起用户选定
    write("ui_select", select_two_stage())
    if "--candidates" in sys.argv:
        for name, fn in CANDIDATES.items():
            write(f"ui_select_{name}", fn(), out_dir=CAND_DIR)
