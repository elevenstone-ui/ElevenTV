#!/usr/bin/env bash
# build_delivery.sh —— 交付出包的唯一入口（强制 clean）
#
# 为什么必须 clean：
#   AGP 增量打包在 dex 重新切片后不重算 ZIP 条目布局，被挪动的 dex 原位留成空洞，
#   再经 zipalign 页对齐放大到 150~300KB。空洞是合法填充，签名/安装/完整性都不报错，
#   唯一症状就是包体积虚胖。历史上反复出现（2.1.12/17/29/32/39/46/56/62/67/75/95），
#   靠人记得 clean 迟早会漏。本脚本把 clean 固化为出包第一步，杜绝增量布局复用。
#
# 用法：
#   ./scripts/build_delivery.sh
#
# 产出：工作区根目录 ElevenTV-<versionName>-debug.apk
# 校验：aapt2 badging 版本 + apksigner v2 签名 + ZIP 完整性 + SHA-256
# 退出码：0 出包成功；1 任一步失败
#
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
cd "$ROOT" || exit 1

export JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
export PATH="$JAVA_HOME/bin:$PATH"

die() { echo "❌ $1"; exit 1; }

# 2.4.13（审查 P0-1 后续）：APK 必须与提交的源码同源。工作区有未提交改动时
# 直接出包，事后打 tag 指向的源码就可能和包里代码不一致。先提交再出包；
# 仅本地临时验证时才用 ALLOW_DIRTY=1 跳过。
if [ -n "$(git status --porcelain 2>/dev/null)" ] && [ "${ALLOW_DIRTY:-0}" != "1" ]; then
    echo "❌ 工作区有未提交改动，APK 会与源码不同源："
    git status --short | sed 's/^/      /'
    die "请先提交改动后再出包（仅临时验证可用 ALLOW_DIRTY=1 跳过）"
fi
if [ "${ALLOW_DIRTY:-0}" = "1" ] && [ -n "$(git status --porcelain 2>/dev/null)" ]; then
    echo "⚠️  ALLOW_DIRTY=1：工作区有未提交改动，本次交付包不保证与 tag 同源"
fi

# 版本号从 build.gradle.kts 读，避免脚本里再写一份导致两处漂移
VC=$(grep -E 'versionCode\s*=' app/build.gradle.kts | head -1 | grep -oE '[0-9]+')
VN=$(grep -E 'versionName\s*=' app/build.gradle.kts | head -1 | grep -oE '"[^"]+"' | tr -d '"')
[ -n "$VC" ] && [ -n "$VN" ] || die "读不到 versionCode / versionName"

SRC="$ROOT/app/build/outputs/apk/debug/app-debug.apk"
OUT="$ROOT/../ElevenTV-${VN}-debug.apk"
GRADLE_LOG="$(mktemp)"

echo "=== 交付出包：${VN}（versionCode ${VC}）==="
echo "第一步 clean：丢弃增量布局，强制 dex 按字典序重写 ZIP"
./gradlew clean :app:compileDebugKotlin :app:testDebugUnitTest :app:assembleDebug \
    --offline --console=plain >"$GRADLE_LOG" 2>&1
if grep -q "BUILD SUCCESSFUL" "$GRADLE_LOG"; then
    echo "  ✅ clean + 编译 + 单测 + assemble 完成"
else
    echo "  ❌ 构建失败"
    grep -E "^e:|error:|FAILED" "$GRADLE_LOG" | head -12 | sed 's/^/      /'
    rm -f "$GRADLE_LOG"
    exit 1
fi
rm -f "$GRADLE_LOG"

[ -f "$SRC" ] || die "未找到产物 $SRC"
cp "$SRC" "$OUT" || die "复制到 $OUT 失败"
echo "  ✅ 已交付：$OUT"

# ---- 校验（与 pre_review 的交付包检查同一套）----
AAPT2=$(find "$HOME/Library/Android/sdk/build-tools" -name aapt2 2>/dev/null | sort -V | tail -1)
APKSIGNER=$(find "$HOME/Library/Android/sdk/build-tools" -name apksigner 2>/dev/null | sort -V | tail -1)

if [ -n "$AAPT2" ]; then
    BADGING=$("$AAPT2" dump badging "$OUT" 2>/dev/null | grep -E "^package:" | head -1)
    case "$BADGING" in
        *"versionCode='$VC'"*) echo "  ✅ badging 版本一致（${VC}）" ;;
        *) die "badging 版本不一致：$BADGING" ;;
    esac
fi
if [ -n "$APKSIGNER" ]; then
    "$APKSIGNER" verify "$OUT" >/dev/null 2>&1 \
        && echo "  ✅ v2 签名校验通过" \
        || die "签名校验失败"
fi
unzip -tq "$OUT" >/dev/null 2>&1 \
    && echo "  ✅ ZIP 完整性 OK" \
    || die "ZIP 损坏"

echo "  字节数：$(stat -f%z "$OUT")"
echo "  SHA-256：$(shasum -a 256 "$OUT" | awk '{print $1}')"
echo "✅ 出包完成"
