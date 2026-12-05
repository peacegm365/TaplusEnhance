#!/system/bin/sh
# 小米传送门增强模块 手机端 Root 一键编译
# 前台：检查环境 -> 读取版本 -> 启动后台 Worker -> 退出
# Worker：独立进程组 -> 编译监控 -> 进度通知 -> 产物落地 -> 记录结果
# 结构对齐 AppMarket/编译.sh；不依赖 Termux API / Node.js
#
# 用法：
#   sh 编译.sh              交互/直接编译 release
#   sh 编译.sh --quiet      跳过交互直接编译
#   sh 编译.sh --worker <log> <version>   （内部入口，勿手动调用）

set -eu

# ---------- 路径（以脚本所在目录为工程根，目录改名自动适配） ----------

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
PROJECT="$SCRIPT_DIR"
SRC="$PROJECT/TaplusEnhance-mian"
OUT="$PROJECT/_out"
APK_DIR="$OUT/apks"
BUILD_SCRIPT="$PROJECT/_scripts/chroot-outer.sh"
SELF="$PROJECT/编译.sh"

BUILD_DIR="$PROJECT/_build"
RUNTIME="$BUILD_DIR/runtime"
LOG_DIR="$BUILD_DIR/logs"
HISTORY="$BUILD_DIR/build-history.tsv"
TOTAL_FILE="$BUILD_DIR/.task_total"

NOTIFY_TAG='taplus_build'
MAX_SECONDS=1800
HEARTBEAT_INTERVAL=10
LOG_KEEP=20

# ---------- 通用工具 ----------

now() { date +%s; }

atomic_write() {
    printf '%s\n' "$2" > "$1.tmp" && mv "$1.tmp" "$1"
}

esc() {
    printf '%s' "$1" | sed "s/'/'\\\\''/g"
}

fmt_duration() {
    d="$1"
    case "$d" in
        ''|*[!0-9]*) printf '?'; return 0 ;;
    esac
    if [ "$d" -ge 60 ]; then
        printf '%dm%02ds' "$((d / 60))" "$((d % 60))"
    else
        printf '%ds' "$d"
    fi
}

notify() {
    pct="$1"
    label="$2"

    command -v cmd >/dev/null 2>&1 || return 0

    if [ "$pct" -ge 0 ]; then
        msg="${pct}% · $label"
    else
        msg="$label"
    fi

    full="cmd notification post -t '传送门增强编译' '$NOTIFY_TAG' '$(esc "$msg")'"

    if [ "$(id -u)" = 0 ]; then
        su -lp 2000 -c "$full" >/dev/null 2>&1 ||
            su -c "$full" >/dev/null 2>&1
    else
        sh -c "$full" >/dev/null 2>&1
    fi

    return 0
}

write_status() {
    mkdir -p "$RUNTIME"
    {
        printf 'channel=%s\n' "$CHANNEL"
        printf 'version=%s\n' "$TARGET_VERSION"
        printf 'status=%s\n' "$1"
        printf 'detail=%s\n' "$2"
        printf 'pid=%s\n' "$$"
        printf 'updated=%s\n' "$(now)"
        printf 'log=%s\n' "$LOG"
    } > "$RUNTIME/current-task.tmp"
    mv "$RUNTIME/current-task.tmp" "$RUNTIME/current-task"
}

record_history() {
    mkdir -p "$BUILD_DIR"
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
        "$(date '+%Y-%m-%d %H:%M:%S')" \
        "$CHANNEL" \
        "$TARGET_VERSION" \
        "$1" \
        "$2" \
        "$3" \
        "$4" >> "$HISTORY"
}

cleanup_logs() {
    [ -d "$LOG_DIR" ] || return 0
    find "$LOG_DIR" -type f -name '*.log' \
        ! -path "$LOG" -print 2>/dev/null |
        sort -r |
        awk -v keep="$((LOG_KEEP - 1))" 'NR > keep { print }' |
        while IFS= read -r old_log; do
            [ -f "$old_log" ] && rm -f "$old_log"
        done
}

# ---------- 后台进程管理 ----------

WRAP_PID=0

terminate_build() {
    pid="$WRAP_PID"
    [ "$pid" -gt 0 ] 2>/dev/null || return 0

    kill -TERM -- "-$pid" 2>/dev/null ||
        kill -TERM "$pid" 2>/dev/null || true

    i=0
    while [ "$i" -lt 5 ]; do
        kill -0 "$pid" 2>/dev/null || break
        sleep 1
        i=$((i + 1))
    done

    kill -KILL -- "-$pid" 2>/dev/null ||
        kill -KILL "$pid" 2>/dev/null || true

    wait "$pid" 2>/dev/null || true
    WRAP_PID=0
}

# ---------- Alpha 计数状态（worker 与前台共用，必须在 worker() 之前定义） ----------

ALPHA_STATE_DIR="$BUILD_DIR/alpha-state"
ALPHA_STATE="$ALPHA_STATE_DIR/state.json"

# 读 state.json 的 last_success（base 由调用方传入）；base 变了归 1
next_alpha() {
    base="$1"
    n=1
    if [ -f "$ALPHA_STATE" ]; then
        sbase=$(sed -n 's/.*"base"[ \t]*:[ \t]*"\([^"]*\)".*/\1/p' "$ALPHA_STATE")
        slast=$(sed -n 's/.*"last_success"[ \t]*:[ \t]*\([0-9][0-9]*\).*/\1/p' "$ALPHA_STATE")
        if [ -n "$slast" ] && [ "$sbase" = "$base" ]; then
            n=$((slast + 1))
        fi
    fi
    printf '%s' "$n"
}

# 成功落地后写回状态；worker 后台进程也调用它
commit_alpha() {
    base="$1"
    num="$2"
    mkdir -p "$ALPHA_STATE_DIR"
    printf '{"base": "%s", "last_success": %s}\n' "$base" "$num" \
        > "$ALPHA_STATE.tmp" && mv "$ALPHA_STATE.tmp" "$ALPHA_STATE"
}

# ---------- worker ----------

worker() {
    set +e

    CHANNEL="$1"
    LOG="$2"
    TARGET_VERSION="$3"

    FLAG="$LOG.done"
    START_TS=$(now)
    LAST_HEARTBEAT=0
    LAST_PCT=-1
    TASKS=0
    FINALIZED=0

    mkdir -p "$BUILD_DIR" "$RUNTIME" "$LOG_DIR" "$APK_DIR"

    # 原子锁：禁止同时跑两个编译
    LOCK_DIR="$RUNTIME/build.lock"

    if ! mkdir "$LOCK_DIR" 2>/dev/null; then
        OLD_PID=$(cat "$LOCK_DIR/pid" 2>/dev/null)

        if [ -n "$OLD_PID" ] && kill -0 "$OLD_PID" 2>/dev/null; then
            notify -1 "已有编译任务运行中"
            return 1
        fi

        rm -rf "$LOCK_DIR"

        if ! mkdir "$LOCK_DIR" 2>/dev/null; then
            notify -1 "无法取得编译锁"
            return 1
        fi
    fi

    printf '%s\n' "$$" > "$LOCK_DIR/pid"

    cleanup_worker() {
        exit_code=$?

        if [ "$FINALIZED" -eq 0 ]; then
            terminate_build
            DUR_TXT=$(fmt_duration "$(( $(now) - START_TS ))")
            notify -1 "编译进程异常退出 · 耗时 $DUR_TXT · $TARGET_VERSION"
            write_status failed "worker异常退出 · 耗时 $DUR_TXT"
            record_history failed "$exit_code" \
                "$(( $(now) - START_TS ))" "$TASKS"
        fi

        if [ -f "$LOCK_DIR/pid" ] &&
            [ "$(cat "$LOCK_DIR/pid" 2>/dev/null)" = "$$" ]; then
            rm -rf "$LOCK_DIR"
        fi
    }

    signal_worker() {
        sig="$1"
        FINALIZED=1
        terminate_build
        DUR_TXT=$(fmt_duration "$(( $(now) - START_TS ))")
        notify -1 "编译被中断($sig) · 耗时 $DUR_TXT · $TARGET_VERSION"
        write_status interrupted "$sig"
        record_history interrupted "$sig" \
            "$(( $(now) - START_TS ))" "$TASKS"
        exit 130
    }

    trap cleanup_worker EXIT
    trap 'signal_worker INT' INT
    trap 'signal_worker TERM' TERM
    trap 'signal_worker HUP' HUP

    rm -f "$FLAG"

    # 自适应 Task 分母
    TASK_TOTAL=42
    if [ -s "$TOTAL_FILE" ]; then
        TASK_TOTAL=$(cat "$TOTAL_FILE")
    fi
    case "$TASK_TOTAL" in
        ''|*[!0-9]*) TASK_TOTAL=42 ;;
    esac
    [ "$TASK_TOTAL" -lt 10 ] && TASK_TOTAL=42

    write_status running "准备编译"
    notify 0 "准备编译 · $TARGET_VERSION"

    # 独立进程组，超时可整体清理
    setsid sh -c '
        unshare -m -- sh "$1" "$2" "$3" > "$4" 2>&1
        rc=$?
        printf "%s\n" "$rc" > "$5"
        exit "$rc"
    ' _ "$BUILD_SCRIPT" "$CHANNEL" "$TARGET_VERSION" "$LOG" "$FLAG" &

    WRAP_PID=$!

    # ---------- 日志进度解析 ----------

    scan_log() {
        [ -f "$LOG" ] || return 0

        TASKS=$(grep -c '^> Task ' "$LOG" 2>/dev/null | tr -d '[:space:]')
        [ -n "$TASKS" ] || TASKS=0

        p=1

        grep -q 'staging source' "$LOG" 2>/dev/null && p=2

        if [ "$TASKS" -gt 0 ]; then
            tp=$((TASKS * 88 / TASK_TOTAL))
            [ "$tp" -gt 88 ] && tp=88
            [ "$tp" -gt "$p" ] && p=$tp
        fi

        grep -q 'assembleRelease' "$LOG" 2>/dev/null && [ "$p" -lt 20 ] && p=20

        # 产物阶段
        if grep -q '^APK:' "$LOG" 2>/dev/null; then
            p=92
        fi
        if grep -q 'COPIED:' "$LOG" 2>/dev/null; then
            p=97
        fi

        if [ "$p" -gt "$LAST_PCT" ]; then
            LAST_PCT="$p"
            DUR_TXT=$(fmt_duration "$(( $(now) - START_TS ))")
            notify "$p" "编译中 · 已用 $DUR_TXT · $TARGET_VERSION"
        fi
    }

    # ---------- 主监控循环 ----------

    while :; do
        scan_log

        current_time=$(now)

        if [ $((current_time - LAST_HEARTBEAT)) -ge "$HEARTBEAT_INTERVAL" ]; then
            atomic_write "$RUNTIME/heartbeat" "$current_time"
            DUR_TXT=$(fmt_duration "$((current_time - START_TS))")
            write_status running "编译中 ${LAST_PCT}% · 已用 $DUR_TXT"
            LAST_HEARTBEAT="$current_time"
        fi

        if [ -f "$FLAG" ]; then
            scan_log

            wait "$WRAP_PID" 2>/dev/null
            rc=$(cat "$FLAG" 2>/dev/null)
            [ -n "$rc" ] || rc=1

            DURATION=$(( $(now) - START_TS ))
            DUR_TXT=$(fmt_duration "$DURATION")

            if [ "$rc" = 0 ]; then
                if [ "$TASKS" -gt 0 ]; then
                    atomic_write "$TOTAL_FILE" "$TASKS"
                fi

                DEST=$(sed -n 's/^COPIED:[[:space:]]*//p' "$LOG" |
                    tail -n 1 | tr -d '\r')

                FINALIZED=1
                # 成功落地后推进 Alpha 计数（对齐 AppMarket）
                case "$TARGET_VERSION" in
                    *Alpha[0-9]*)
                        abase=${TARGET_VERSION%%Alpha*}
                        anum=${TARGET_VERSION##*Alpha}
                        anum=${anum%%+*}
                        anum=${anum%%-*}
                        case "$anum" in
                            ''|*[!0-9]*) : ;;
                            *) commit_alpha "$abase" "$anum" ;;
                        esac
                        ;;
                esac
                notify 100 "完成 · 耗时 $DUR_TXT · $TARGET_VERSION"
                write_status success "${DEST:-产物未落地}"
                record_history success 0 "$DURATION" "$TASKS"

                echo "编译完成：$TARGET_VERSION · 耗时 $DUR_TXT · ${DEST:-?}" >> "$LOG"

                WRAP_PID=0
                cleanup_logs
                return 0
            else
                FINALIZED=1
                notify -1 "编译失败(退出码 $rc) · 耗时 $DUR_TXT · $TARGET_VERSION"
                write_status failed "退出码 $rc · 耗时 $DUR_TXT"
                record_history failed "$rc" "$DURATION" "$TASKS"

                echo "编译失败：$TARGET_VERSION · 退出码 $rc · 耗时 $DUR_TXT" >> "$LOG"

                WRAP_PID=0
                cleanup_logs
                return "$rc"
            fi
        fi

        if ! kill -0 "$WRAP_PID" 2>/dev/null; then
            sleep 1

            if [ ! -f "$FLAG" ]; then
                FINALIZED=1
                DUR_TXT=$(fmt_duration "$(( $(now) - START_TS ))")
                notify -1 "编译进程异常终止 · 耗时 $DUR_TXT · $TARGET_VERSION"
                write_status failed "构建进程消失 · 耗时 $DUR_TXT"
                record_history failed 255 \
                    "$(( $(now) - START_TS ))" "$TASKS"
                WRAP_PID=0
                return 1
            fi
        fi

        if [ $((current_time - START_TS)) -gt "$MAX_SECONDS" ]; then
            terminate_build

            FINALIZED=1
            DUR_TXT=$(fmt_duration "$(( $(now) - START_TS ))")
            notify -1 "超时(>${MAX_SECONDS}s) · 耗时 $DUR_TXT · $TARGET_VERSION"
            write_status timeout "超过${MAX_SECONDS}s · 耗时 $DUR_TXT"
            record_history timeout 124 \
                "$(( $(now) - START_TS ))" "$TASKS"

            return 124
        fi

        sleep 2
    done
}

# ---------- Worker 入口 ----------

case "${1:-}" in
    --worker)
        worker "${2:-release}" "${3:-}" "${4:-}"
        exit $?
        ;;
esac

# ---------- 前台入口 ----------

if [ "$(id -u)" != 0 ]; then
    echo '请以 root 身份运行。' >&2
    exit 1
fi

if [ ! -f "$BUILD_SCRIPT" ] || [ ! -d "$SRC/app/src" ] || [ ! -f "$SELF" ]; then
    echo '找不到工程或构建脚本，请检查目录。' >&2
    exit 1
fi

if ! command -v unshare >/dev/null 2>&1 ||
    ! command -v setsid >/dev/null 2>&1 ||
    ! command -v chroot >/dev/null 2>&1; then
    echo '缺少 unshare/setsid/chroot，无法启动编译。' >&2
    exit 1
fi

mkdir -p "$OUT" "$APK_DIR" "$BUILD_DIR" "$RUNTIME" "$LOG_DIR"

# ---------- 版本号计算（对齐 AppMarket：持久化 Alpha 计数） ----------

VERSION=$(sed -n \
    's/.*moduleBaseVersion[ \t]*=[ \t]*"\([^"]*\)".*/\1/p' \
    "$SRC/app/build.gradle.kts" | head -n 1)

[ -n "$VERSION" ] || VERSION='0.0'
BASE_VERSION="$VERSION"

ALPHA_STATE_DIR="$BUILD_DIR/alpha-state"
ALPHA_STATE="$ALPHA_STATE_DIR/state.json"
mkdir -p "$ALPHA_STATE_DIR"

ALPHA_NEXT=$(next_alpha "$BASE_VERSION")
BUILD_N=$(find "$APK_DIR" -mindepth 1 -maxdepth 1 -type f -name '*.apk' 2>/dev/null |
    wc -l | tr -d ' ')

# 默认通道 alpha；--release 或 BUILD_CHANNEL=release 可覆盖
CHANNEL="${BUILD_CHANNEL:-alpha}"
case "${1:-}" in
    --release) CHANNEL='release' ;;
esac
TIMESTAMP=$(date '+%Y%m%d-%H%M%S')
case "$CHANNEL" in
    release) TARGET_VERSION="$BASE_VERSION" ;;
    *)
        CHANNEL='alpha'
        TARGET_VERSION="${BASE_VERSION}Alpha$ALPHA_NEXT"
        ;;
esac

# ---------- 交互 ----------

case "${1:-}" in
    --quiet|-q)
        ;;
    *)
        ALPHA_DONE=$((ALPHA_NEXT - 1))
cat <<INFO
 小米传送门增强模块 一键编译
 ------------ 版本: $VERSION   已编译 Alpha: $ALPHA_DONE 个 (下一个 Alpha$ALPHA_NEXT)   产物: $BUILD_N 个
 ------------
 ------------ 通道: $CHANNEL  本次: $TARGET_VERSION
 ------------

 ------------ 编译方式: chroot(Ubuntu rootfs) + Gradle assembleRelease
INFO
        printf '回车开始编译，输入 c 取消: '
        IFS= read -r answer
        case "$answer" in
            c|C|取消)
                echo '已取消。'
                exit 2
                ;;
        esac
        ;;
esac

LOG="$LOG_DIR/release-${TIMESTAMP}.log"

nohup setsid sh "$SELF" --worker \
    "$CHANNEL" "$LOG" "$TARGET_VERSION" \
    >/dev/null 2>&1 </dev/null &

WORKER_PID=$!

echo
echo "已提交后台编译任务。"
echo "版本: $TARGET_VERSION"
echo "Worker PID: $WORKER_PID"
echo "日志: $LOG"
echo "状态: $RUNTIME/current-task"
echo "心跳: $RUNTIME/heartbeat"
echo "产物: $APK_DIR"
echo
echo "进度请看通知栏。"

exit 0