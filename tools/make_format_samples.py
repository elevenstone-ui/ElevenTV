#!/usr/bin/env python3
"""生成播放格式兼容性测试样本（真机试播用）。

用 ffmpeg 生成一组只有几秒、体积很小的视频样本，覆盖常见封装 / 视频编码 /
音频编码 / HDR / 内嵌与外挂字幕。把生成目录拷到 NAS 上，在 ElevenTV 里重新
扫描后逐个播放，就能人工确认电视对每种格式的实际兼容性。

用法：
    python3 tools/make_format_samples.py
    python3 tools/make_format_samples.py --out /path/to/dir --force

依赖：本机有 ffmpeg；缺少某个编码器时自动跳过对应样本并提示。
"""
import argparse
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_OUT = ROOT.parent / "ElevenTV-format-samples"

# (文件名, 视频编码器, 音频编码器, 额外参数, 期望的格式识别结果, 说明)
# 期望列与 App 的 PlaybackFormats.parse 对齐：容器 / 视频 / 音频 / 动态范围 / 画质
SAMPLES = [
    ("Movie.2024.1080p.x264.AAC.mkv", "libx264", "aac", [],
     ("mkv", "H.264", "AAC", "-", "1080P"), "最常见的 H.264 + AAC MKV"),
    ("Movie.2024.2160p.x265.HDR10.DDP5.1.mkv", "libx265", "eac3",
     ["-pix_fmt", "yuv420p10le", "-x265-params",
      "log-level=error:colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc"],
     ("mkv", "H.265", "E-AC-3", "HDR10", "4K"), "4K H.265 10bit HDR10 + E-AC-3"),
    ("Movie.2024.1080p.HEVC.AC3.mp4", "libx265", "ac3",
     ["-pix_fmt", "yuv420p", "-tag:v", "hvc1", "-x265-params", "log-level=error"],
     ("mp4", "H.265", "AC-3", "-", "1080P"), "MP4 封装 HEVC + AC-3"),
    ("Movie.2024.1080p.x264.AC3.ts", "libx264", "ac3", ["-f", "mpegts"],
     ("ts", "H.264", "AC-3", "-", "1080P"), "MPEG-TS 封装"),
    ("Movie.2024.1080p.x264.AC3.m2ts", "libx264", "ac3",
     ["-f", "mpegts", "-mpegts_m2ts_mode", "1"],
     ("m2ts", "H.264", "AC-3", "-", "1080P"), "蓝光 M2TS 封装"),
    ("Movie.2024.1080p.x264.AAC.mov", "libx264", "aac", ["-f", "mov"],
     ("mov", "H.264", "AAC", "-", "1080P"), "MOV 封装"),
    ("Movie.2024.2160p.VP9.OPUS.webm", "libvpx-vp9", "libopus",
     ["-b:v", "150k", "-deadline", "realtime", "-cpu-used", "8", "-f", "webm"],
     ("webm", "VP9", "Opus", "-", "4K"), "WebM VP9 + Opus"),
    ("Movie.2024.2160p.AV1.OPUS.mkv", "libaom-av1", "libopus",
     ["-cpu-used", "8", "-b:v", "120k", "-row-mt", "1", "-strict", "experimental"],
     ("mkv", "AV1", "Opus", "-", "4K"), "AV1 + Opus MKV（AV1 编码较慢）"),
    ("Movie.2024.720p.x264.AAC.flv", "libx264", "aac", ["-f", "flv"],
     ("flv", "H.264", "AAC", "-", "720P"), "FLV 封装"),
    ("Movie.2024.480p.XviD.MP3.avi", "libxvid", "libmp3lame", [],
     ("avi", "MPEG-4", "MP3", "-", "480P"), "老式 AVI XviD + MP3"),
    ("Movie.2024.480p.MPEG2.MP3.mpg", "mpeg2video", "libmp3lame", ["-f", "mpeg"],
     ("mpg", "MPEG-2", "MP3", "-", "480P"), "MPEG-2 Program Stream"),
    ("Movie.2024.480p.MPEG4.MP3.mpeg", "mpeg4", "libmp3lame", ["-f", "mpeg"],
     ("mpeg", "MPEG-4", "MP3", "-", "480P"), "MPEG-4 Part 2"),
    ("Movie.2024.1080p.x264.FLAC.mkv", "libx264", "flac", [],
     ("mkv", "H.264", "FLAC", "-", "1080P"), "FLAC 无损音轨"),
    ("Movie.2024.1080p.EmbeddedSub.mkv", "libx264", "aac", ["--embedded-sub"],
     ("mkv", "H.264", "AAC", "-", "1080P"), "MKV 内嵌 SRT 字幕"),
    ("Movie.2024.480p.WMV.WMA.wmv", "wmv2", "wmav2", ["-f", "asf"],
     ("wmv", "-", "-", "-", "480P"), "WMV 封装（播放器不支持，预期失败）"),
]

# 视频编码参数：控制体积/速度，保证 160x120 几秒钟的样本只有几十 KB
VIDEO_ARGS = {
    "libx264": ["-preset", "ultrafast", "-crf", "32"],
    "libx265": ["-preset", "ultrafast", "-crf", "34"],
    "libvpx-vp9": [],
    "libaom-av1": [],
    "libxvid": ["-qscale:v", "8"],
    "mpeg2video": ["-qscale:v", "8"],
    "mpeg4": ["-qscale:v", "8"],
    "wmv2": ["-qscale:v", "8"],
}

AUDIO_ARGS = {
    "aac": ["-b:a", "64k"],
    "ac3": ["-b:a", "96k"],
    "eac3": ["-b:a", "96k"],
    "libmp3lame": ["-b:a", "64k"],
    "libopus": ["-b:a", "48k"],
    "flac": [],
    "wmav2": ["-b:a", "64k"],
}

SUBTITLE_TEXT_SRT = "1\n00:00:00,000 --> 00:00:02,000\n测试字幕 Test subtitle\n"
SUBTITLE_TEXT_ASS = """[Script Info]
ScriptType: v4.00+

[V4+ Styles]
Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
Style: Default,Arial,20,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,1,0,2,10,10,10,1

[Events]
Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
Dialogue: 0,0:00:00.00,0:00:02.00,Default,,0,0,0,,测试字幕 Test subtitle
"""
SUBTITLE_TEXT_VTT = "WEBVTT\n\n00:00.000 --> 00:02.000\nTest subtitle\n"
SUBTITLE_TEXT_TTML = """<?xml version="1.0" encoding="utf-8"?>
<tt xmlns="http://www.w3.org/ns/ttml">
  <body><div><p begin="0s" end="2s">Test subtitle</p></div></body>
</tt>
"""


def available_encoders():
    try:
        out = subprocess.run(
            ["ffmpeg", "-hide_banner", "-encoders"],
            capture_output=True, text=True, check=True,
        ).stdout
    except (OSError, subprocess.CalledProcessError):
        return set()
    names = set()
    for line in out.splitlines():
        parts = line.split()
        if len(parts) >= 2 and len(parts[0]) == 6:
            names.add(parts[1])
    return names


def run(cmd):
    proc = subprocess.run(cmd, capture_output=True, text=True)
    return proc.returncode, (proc.stderr or "").strip()


def make_sample(out_dir: Path, filename, vcodec, acodec, extra, tmp: Path):
    target = out_dir / filename
    duration = 1 if vcodec == "libaom-av1" else 2
    inputs = [
        "-f", "lavfi", "-i", f"testsrc2=size=160x120:rate=10:duration={duration}",
        "-f", "lavfi", "-i", f"sine=frequency=440:sample_rate=48000:duration={duration}",
    ]
    extra = list(extra)
    embedded = "--embedded-sub" in extra
    if embedded:
        sub = tmp / "embedded.srt"
        sub.write_text(SUBTITLE_TEXT_SRT, encoding="utf-8")
        inputs += ["-i", str(sub)]
        extra = [x for x in extra if x != "--embedded-sub"]
    cmd = [
        "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
        *inputs,
        "-c:v", vcodec, *VIDEO_ARGS.get(vcodec, []),
        "-c:a", acodec, *AUDIO_ARGS.get(acodec, []),
        "-shortest",
    ]
    if embedded:
        cmd += ["-c:s", "srt", "-metadata:s:s:0", "language=chi"]
    cmd += [*extra, str(target)]
    return run(cmd)


def write_external_subtitles(out_dir: Path, base: str):
    files = {
        f"{base}.chs.srt": SUBTITLE_TEXT_SRT,
        f"{base}.cht.ass": SUBTITLE_TEXT_ASS,
        f"{base}.eng.vtt": SUBTITLE_TEXT_VTT,
        f"{base}.ttml": SUBTITLE_TEXT_TTML,
    }
    for name, text in files.items():
        (out_dir / name).write_text(text, encoding="utf-8")
    return list(files.keys())


def main():
    parser = argparse.ArgumentParser(description="生成 ElevenTV 播放格式兼容性测试样本")
    parser.add_argument("--out", default=str(DEFAULT_OUT), help=f"输出目录（默认 {DEFAULT_OUT}）")
    parser.add_argument("--force", action="store_true", help="覆盖已存在的样本")
    args = parser.parse_args()

    if not shutil.which("ffmpeg"):
        print("❌ 找不到 ffmpeg，无法生成样本", file=sys.stderr)
        return 2

    out_dir = Path(args.out).expanduser().resolve()
    out_dir.mkdir(parents=True, exist_ok=True)
    encoders = available_encoders()
    print(f"输出目录：{out_dir}")

    manifest_lines = [
        "# filename\tcontainer\tvideo\taudio\trange\tquality\tdescription",
    ]
    made = 0
    skipped = 0
    with tempfile.TemporaryDirectory() as td:
        tmp = Path(td)
        for filename, vcodec, acodec, extra, expect, desc in SAMPLES:
            missing = [e for e in (vcodec, acodec) if e not in encoders]
            if missing:
                print(f"⏭  跳过 {filename}（本机 ffmpeg 缺少编码器：{', '.join(missing)}）")
                skipped += 1
                continue
            target = out_dir / filename
            if target.exists() and not args.force:
                print(f"⏭  已存在 {filename}（加 --force 覆盖）")
                skipped += 1
            else:
                code, err = make_sample(out_dir, filename, vcodec, acodec, extra, tmp)
                if code != 0:
                    print(f"❌ 生成失败 {filename}：{err.splitlines()[-1] if err else 'ffmpeg 错误'}")
                    skipped += 1
                    continue
                print(f"✅ {filename}（{target.stat().st_size} 字节）")
                made += 1
            if target.exists():
                manifest_lines.append("\t".join((filename, *expect, desc)))

    sub_files = write_external_subtitles(out_dir, "Movie.2024.1080p.x264.AAC")
    for name in sub_files:
        manifest_lines.append("\t".join((name, "subtitle", "-", "-", "-", "-", "外挂字幕样本")))
    print(f"✅ 外挂字幕样本 {len(sub_files)} 个（srt / ass / vtt / ttml）")

    manifest = out_dir / "manifest.tsv"
    manifest.write_text("\n".join(manifest_lines) + "\n", encoding="utf-8")
    print(f"清单：{manifest}")
    print(f"完成：生成 {made} 个视频样本，跳过 {skipped} 个。")
    print("把整个目录拷到 NAS 上，在 ElevenTV 里重新扫描后逐个播放即可验证真机兼容性。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
