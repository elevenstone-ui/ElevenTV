#!/usr/bin/env bash
#
# pre_review.sh —— ElevenTV 提交前自动门禁（G0）
#
# 用法：
#   ./scripts/pre_review.sh              # 全量：编译 + 单测 + 棘轮 + 版本 + APK + 泄密
#   ./scripts/pre_review.sh --fast       # 快速：只跑编译 + 棘轮（改完代码随手跑）
#   ./scripts/pre_review.sh --update-baseline   # 把当前计数写成新基线（清理存量后才用）
#
# 退出码：0 全绿；1 存在阻断项（不得进入交付流程）
#
# 设计说明：
#   - 只做「机器能判定」的事，语义判断留给人工审查（见《代码审查标准与流程.md》§3）
#   - 棘轮原则：允许存量债，禁止新增债。基线文件 scripts/review-baseline.env
#   - macOS 自带 bash 3.2，故不使用关联数组等 4.x 特性
#
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
cd "$ROOT" || exit 1

MODE="full"
UPDATE_BASELINE=0
for arg in "$@"; do
    case "$arg" in
        --fast) MODE="fast" ;;
        --update-baseline) UPDATE_BASELINE=1 ;;
        *) echo "未知参数：$arg"; exit 2 ;;
    esac
done

# ---------- 环境 ----------
export JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
export PATH="$JAVA_HOME/bin:$PATH"

FAILS=0
WARNS=0
PASSED=0

# 逐条即时打印：长日志里能直接看到是哪一项红了
pass() { echo "  ✅ $1"; PASSED=$((PASSED + 1)); }
warn() { echo "  🟡 $1"; WARNS=$((WARNS + 1)); }
fail() { echo "  🔴 $1"; FAILS=$((FAILS + 1)); }

echo "=== ElevenTV pre-review（${MODE}） ==="
echo "root: $ROOT"
echo

# ---------- 基线 ----------
BASE_FILE="$SCRIPT_DIR/review-baseline.env"
# 默认值 = 2026-12-10 实测存量（见《代码审查标准与流程.md》§1 G0）
BANG=5
BLOCKING_EXECUTE=4
ITEMS_NO_KEY=1
TODO_MARKS=0
GLOBAL_SCOPE=0
RUN_BLOCKING=0
EMPTY_CATCH=0
PRINT_DEBUG=0
if [ -f "$BASE_FILE" ]; then
    # shellcheck disable=SC1090
    . "$BASE_FILE"
fi

count_matches() {
    # $1 = grep -E 正则；统计 app/src/main 下 *.kt 命中行数
    local n
    n=$(grep -rEn "$1" --include=*.kt app/src/main 2>/dev/null | wc -l | tr -d ' ')
    echo "${n:-0}"
}

# ---------- 1. 反模式棘轮 ----------
echo "--- [1/5] 反模式棘轮 ---"
check_ratchet() {
    # $1 名称  $2 实测值  $3 基线  $4 说明  $5 命中行打印用的正则（'.*' = 不打印）
    local name="$1" actual="$2" base="$3" note="$4" regex="${5:-.*}"
    if [ "$actual" -gt "$base" ]; then
        fail "$name 新增：$actual > 基线 ${base}（${note}）"
        if [ "$regex" != ".*" ]; then
            grep -rEn "$regex" --include=*.kt app/src/main 2>/dev/null | head -5 | sed 's/^/      /'
        fi
    elif [ "$actual" -lt "$base" ]; then
        pass "$name $actual ≤ ${base}（比基线少了，可执行 --update-baseline 收紧）"
    else
        pass "$name $actual = 基线 $base"
    fi
}

ACTUAL_BANG=$(count_matches '!![^=]')
check_ratchet "非空断言 !!" "$ACTUAL_BANG" "$BANG" "改用 ?. / requireNotNull / 显式判空" '!![^=]'

ACTUAL_EXEC=$(count_matches '\.execute\(\)')
# 剩余 2 处均为「接口本身是阻塞的」而非疏漏，新代码不允许再增加：
#   1) Http.kt 的 DoH 解析：OkHttp 的 Dns 接口就是同步的，只能阻塞
#   2) DavHttp.kt 的 WebDAV 请求：对外契约是同步返回 DavResponse，已加 callTimeout 兜总时长
# 直播刷新这类「用户可取消的前台请求」必须走 executeCancellable（enqueue + invokeOnCancellation）。
check_ratchet "阻塞 execute()" "$ACTUAL_EXEC" "$BLOCKING_EXECUTE" "suspend 里阻塞调用无法取消，改 enqueue + invokeOnCancellation" '\.execute\(\)'

ACTUAL_ITEMS=$(grep -rn 'items(' --include=*.kt app/src/main 2>/dev/null | grep -v 'key' | wc -l | tr -d ' ')
check_ratchet "Lazy items 缺 key" "$ACTUAL_ITEMS" "$ITEMS_NO_KEY" "列表项 key 缺失/重复会崩或丢焦点" '.*'

ACTUAL_TODO=$(count_matches '\b(TODO|FIXME|HACK|XXX)\b')
check_ratchet "TODO/FIXME 残留" "$ACTUAL_TODO" "$TODO_MARKS" "要么做，要么开 issue，不要留注释债" '\b(TODO|FIXME|HACK|XXX)\b'

ACTUAL_SCOPE=$(count_matches 'GlobalScope')
check_ratchet "GlobalScope" "$ACTUAL_SCOPE" "$GLOBAL_SCOPE" "脱离生命周期的协程会泄漏" 'GlobalScope'

ACTUAL_RUNB=$(count_matches '\brunBlocking\b')
check_ratchet "runBlocking（主源码）" "$ACTUAL_RUNB" "$RUN_BLOCKING" "会阻塞线程，需要时只在测试里用" '\brunBlocking\b'

ACTUAL_CATCH=$(grep -rEn 'catch[^{]*\{[[:space:]]*\}' --include=*.kt app/src/main 2>/dev/null | wc -l | tr -d ' ')
check_ratchet "空 catch 吞异常" "$ACTUAL_CATCH" "$EMPTY_CATCH" "至少记一行日志，否则故障不可诊断" '.*'

ACTUAL_PRINT=$(grep -rEn '\b(printStackTrace|\bprintln\()' --include=*.kt app/src/main 2>/dev/null | wc -l | tr -d ' ')
check_ratchet "print/printStackTrace" "$ACTUAL_PRINT" "$PRINT_DEBUG" "统一用 Log + TAG" '.*'
echo

# ---------- 2. 敏感信息 ----------
echo "--- [2/5] 敏感信息 ---"
SECRET_HITS=$(grep -rEn 'Log\.[diwe]\(' --include=*.kt app/src/main 2>/dev/null \
    | awk '{ l=$0; sub(/^[^:]*:[0-9]+:/, "", l); if (tolower(l) ~ /password|passwd|token|secret|api[-_]?key/) print $0 }' \
    | grep -Eiv 'hasPassword|passwordNeeds|withoutPassword' | wc -l | tr -d ' ')
if [ "${SECRET_HITS:-0}" -gt 0 ]; then
    fail "疑似凭证进入日志：${SECRET_HITS} 处（会被设备日志/崩溃报告带走）"
    grep -rEn 'Log\.[diwe]\(' --include=*.kt app/src/main 2>/dev/null \
        | awk '{ l=$0; sub(/^[^:]*:[0-9]+:/, "", l); if (tolower(l) ~ /password|passwd|token|secret|api[-_]?key/) print $0 }' \
        | head -5 | sed 's/^/      /'
else
    pass "日志中无凭证字样（只匹配日志正文，不看文件名）"
fi
echo

# ---------- 3. 编译 / 单测 ----------
echo "--- [3/5] 编译与单测 ---"
GRADLE_LOG="$(mktemp)"
if [ "$MODE" = "fast" ]; then
    ./gradlew :app:compileDebugKotlin --offline --console=plain >"$GRADLE_LOG" 2>&1
    if grep -q "BUILD SUCCESSFUL" "$GRADLE_LOG"; then
        pass "compileDebugKotlin"
    else
        fail "compileDebugKotlin 失败"
        grep -E "^e:|error:" "$GRADLE_LOG" | head -8 | sed 's/^/      /'
    fi
else
    ./gradlew :app:compileDebugKotlin :app:testDebugUnitTest --offline --console=plain >"$GRADLE_LOG" 2>&1
    if grep -q "BUILD SUCCESSFUL" "$GRADLE_LOG"; then
        pass "compileDebugKotlin + testDebugUnitTest"
        TEST_SUM=$(python3 - <<'PY'
import glob, re, sys
t = f = e = 0
for x in glob.glob('app/build/test-results/testDebugUnitTest/*.xml'):
    h = open(x, encoding='utf-8').read()
    m = re.search(r'<testsuite[^>]*tests="(\d+)" skipped="(\d+)" failures="(\d+)" errors="(\d+)"', h)
    if m:
        t += int(m.group(1)); f += int(m.group(3)); e += int(m.group(4))
print(f"{t} tests / {f} failures / {e} errors")
PY
)
        echo "      单测：$TEST_SUM"
        case "$TEST_SUM" in
            *"0 failures / 0 errors"*) pass "单测全绿（${TEST_SUM}）" ;;
            *) fail "单测有失败（${TEST_SUM}）" ;;
        esac
    else
        fail "构建/单测失败"
        grep -E "^e:|error:|FAILED" "$GRADLE_LOG" | head -8 | sed 's/^/      /'
    fi
fi
rm -f "$GRADLE_LOG"
echo

# ---------- 4. 版本号单调 ----------
echo "--- [4/5] 版本号 ---"
VC=$(grep -E 'versionCode\s*=' app/build.gradle.kts | head -1 | grep -oE '[0-9]+')
VN=$(grep -E 'versionName\s*=' app/build.gradle.kts | head -1 | grep -oE '"[^"]+"' | tr -d '"')
PATCH=$(echo "$VN" | grep -oE '2\.1\.[0-9]+' | awk -F. '{print $3}')
echo "      当前：versionCode=$VC  versionName=$VN"

# 历史交付包里的最大补丁号（同目录下 ElevenTV-2.1.N-*.apk）
MAX_APK_PATCH=0
for f in "$ROOT"/../ElevenTV-2.1.*-webdav-debug.apk; do
    [ -e "$f" ] || continue
    p=$(basename "$f" | grep -oE '2\.1\.[0-9]+' | awk -F. '{print $3}')
    [ -n "$p" ] && [ "$p" -gt "$MAX_APK_PATCH" ] && MAX_APK_PATCH=$p
done
if [ -z "$PATCH" ]; then
    warn "versionName 不是 2.1.N 形式，跳过单调检查"
elif [ "$PATCH" -eq "$MAX_APK_PATCH" ]; then
    pass "版本与最新交付包一致（2.1.${PATCH}）"
elif [ "$PATCH" -gt "$MAX_APK_PATCH" ]; then
    pass "版本已递增（2.1.$PATCH > 历史最大 2.1.${MAX_APK_PATCH}）"
else
    fail "版本倒退：当前 2.1.$PATCH < 历史最大 2.1.${MAX_APK_PATCH}（安装会冲突）"
fi
echo

# ---------- 5. APK 三项（存在交付包时才查） ----------
echo "--- [5/5] 交付包完整性 ---"
# 交付包命名约定：ElevenTV-<versionName>-debug.apk（versionName 已含 -webdav）
APK="$ROOT/../ElevenTV-${VN}-debug.apk"
if [ -f "$APK" ]; then
    AAPT2=$(find "$HOME/Library/Android/sdk/build-tools" -name aapt2 2>/dev/null | sort -V | tail -1)
    APKSIGNER=$(find "$HOME/Library/Android/sdk/build-tools" -name apksigner 2>/dev/null | sort -V | tail -1)
    if [ -n "$AAPT2" ]; then
        BADGING=$("$AAPT2" dump badging "$APK" 2>/dev/null | grep -E "^package:" | head -1)
        case "$BADGING" in
            *"versionCode='$VC'"*) pass "APK versionCode 与源码一致（${VC}）" ;;
            *) fail "APK 与源码版本不一致：$BADGING" ;;
        esac
    else
        warn "未找到 aapt2，跳过 badging 校验"
    fi
    if [ -n "$APKSIGNER" ]; then
        if "$APKSIGNER" verify "$APK" >/dev/null 2>&1; then
            pass "APK 签名校验通过"
        else
            fail "APK 签名校验失败"
        fi
    else
        warn "未找到 apksigner，跳过签名校验"
    fi
    if unzip -tq "$APK" >/dev/null 2>&1; then
        pass "APK zip 完整性 OK（$(stat -f%z "$APK") 字节）"
    else
        fail "APK zip 损坏"
    fi
    # 增量打包空洞：zip 完整性/签名/badging 全绿也照样存在，必须单独体检 ZIP 布局。
    # 用 apk_integrity.py 算条目间空隙 + 查 dex 字典序；>100KB 或乱序即拦下。
    APK_LAYOUT=$(python3 "$SCRIPT_DIR/apk_integrity.py" "$APK" 2>&1)
    APK_LAYOUT_RC=$?
    APK_LAYOUT_HEAD=$(echo "$APK_LAYOUT" | head -1)
    case $APK_LAYOUT_RC in
        0) pass "APK 打包结构干净（${APK_LAYOUT_HEAD}）" ;;
        1) fail "APK 有增量打包空洞，需 clean 重建：${APK_LAYOUT_HEAD}" ;;
        *) warn "APK 结构体检未能执行：${APK_LAYOUT_HEAD}" ;;
    esac
else
    warn "未找到 ${APK}（本轮未出包，跳过）"
fi
echo

# ---------- 基线更新 ----------
if [ "$UPDATE_BASELINE" = "1" ]; then
    cat >"$BASE_FILE" <<EOF
# 反模式基线（棘轮）：只允许变小，不允许变大。清理存量后执行 --update-baseline 收紧。
# 生成时间：$(date '+%Y-%m-%d %H:%M:%S')
BANG=$ACTUAL_BANG
BLOCKING_EXECUTE=$ACTUAL_EXEC
ITEMS_NO_KEY=$ACTUAL_ITEMS
TODO_MARKS=$ACTUAL_TODO
GLOBAL_SCOPE=$ACTUAL_SCOPE
RUN_BLOCKING=$ACTUAL_RUNB
EMPTY_CATCH=$ACTUAL_CATCH
PRINT_DEBUG=$ACTUAL_PRINT
EOF
    echo "基线已更新：$BASE_FILE"
    echo
fi

# ---------- 汇总 ----------
echo "=== 汇总 ==="
echo "  通过 $PASSED 项 · 提示 $WARNS 项 · 阻断 $FAILS 项"
if [ "$FAILS" -gt 0 ]; then
    echo "结论：🔴 $FAILS 项阻断（$WARNS 项提示）——不得进入交付流程"
    exit 1
fi
echo "结论：✅ 全绿（$WARNS 项提示）——可进入 G1 自查 / G2 审查"
exit 0
