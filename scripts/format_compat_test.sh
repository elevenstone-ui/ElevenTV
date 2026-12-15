#!/usr/bin/env bash
#
# format_compat_test.sh —— 播放格式兼容性测试体系入口
#
# 用法：
#   ./scripts/format_compat_test.sh                  # 跑 JVM 格式兼容性矩阵单测
#   ./scripts/format_compat_test.sh --with-samples   # 顺带用 ffmpeg 生成真机试播样本
#
# 矩阵单测覆盖：格式清单完整性、文件名识别（容器/编码/HDR/画质/字幕）、
# 设备能力判定、应用内自检用例、外挂字幕匹配与播放器纯逻辑回归。
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
cd "$ROOT" || exit 1

WITH_SAMPLES=0
for arg in "$@"; do
    case "$arg" in
        --with-samples) WITH_SAMPLES=1 ;;
        *) echo "未知参数：$arg"; exit 2 ;;
    esac
done

export JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
export PATH="$JAVA_HOME/bin:$PATH"

echo "=== 播放格式兼容性测试体系 ==="
echo "root: $ROOT"
echo
echo "--- [1/2] JVM 格式兼容性矩阵 ---"
if ./gradlew :app:testDebugUnitTest \
    --tests "com.eleventv.tv.ui.player.PlaybackFormatsTest" \
    --tests "com.eleventv.tv.ui.player.FormatSelfTestTest" \
    --tests "com.eleventv.tv.ui.player.ExternalSubtitleTest" \
    --tests "com.eleventv.tv.ui.player.PlayerCompatTest" \
    --tests "com.eleventv.tv.ui.player.SubtitleLanguageTest" \
    --tests "com.eleventv.tv.ui.player.SubtitleToneTest" \
    --tests "com.eleventv.tv.ui.player.PlaybackRulesTest" \
    --tests "com.eleventv.tv.ui.player.PlayerPolicyTest" \
    --tests "com.eleventv.tv.ui.player.BufferTuningTest" \
    --tests "com.eleventv.tv.data.scan.FilenameParserTest" \
    --tests "com.eleventv.tv.ui.TechFactsTest" \
    --console=plain -q; then
    echo "✅ 格式兼容性矩阵单测全部通过"
else
    echo "❌ 格式兼容性矩阵单测失败"
    exit 1
fi

if [ "$WITH_SAMPLES" = "1" ]; then
    echo
    echo "--- [2/2] 生成真机试播样本 ---"
    python3 tools/make_format_samples.py || exit 1
else
    echo
    echo "（加 --with-samples 可用 ffmpeg 生成真机试播样本）"
fi
